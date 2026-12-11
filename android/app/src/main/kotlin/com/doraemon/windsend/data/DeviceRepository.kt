package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    data class Ready(val devices: List<DeviceProfile>) : DeviceStoreState
}

/**
 * Atomic, non-blocking JSON repository for persisted [DeviceProfile] records.
 *
 * Keeps [DeviceStoreState.Loading] distinct from an empty [DeviceStoreState.Ready] list so Home
 * never flashes empty-state onboarding while the tiny JSON file hydrates asynchronously off-main.
 */
class DeviceRepository(
    private val storageFile: File,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val mutationMutex = Mutex()
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
        prettyPrint = false
    }

    private var hydrated = false
    private val hydratedSignal = CompletableDeferred<Unit>()
    private val _state = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Loading)
    val state: StateFlow<DeviceStoreState> = _state.asStateFlow()

    val isHydrated: Boolean
        get() = hydratedSignal.isCompleted

    suspend fun awaitHydrated() {
        if (hydratedSignal.isCompleted) return
        hydratedSignal.await()
    }

    fun currentDevices(): List<DeviceProfile> {
        return when (val current = _state.value) {
            DeviceStoreState.Loading -> emptyList()
            is DeviceStoreState.Ready -> current.devices
        }
    }

    fun findById(deviceId: String): DeviceProfile? {
        return currentDevices().firstOrNull { it.id == deviceId }
    }

    suspend fun hydrate() {
        mutationMutex.withLock {
            if (hydrated) return
            val loaded = loadFromDisk()
            val pendingInMemory = currentDevices()
            val merged = if (pendingInMemory.isEmpty()) {
                loaded
            } else {
                val pendingIds = pendingInMemory.mapTo(HashSet()) { it.id }
                loaded.filterNot { it.id in pendingIds } + pendingInMemory
            }
            hydrated = true
            _state.value = DeviceStoreState.Ready(merged)
            hydratedSignal.complete(Unit)
            if (pendingInMemory.isNotEmpty()) {
                persistToDisk(merged)
            }
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.STORAGE,
                event = "devices.hydrated",
                fields = mapOf("count" to merged.size.toString()),
            )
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

    suspend fun updateById(
        deviceId: String,
        transform: (DeviceProfile) -> DeviceProfile,
    ): DeviceProfile? {
        return mutationMutex.withLock {
            val base = ensureHydratedLocked()
            val index = base.indexOfFirst { it.id == deviceId }
            if (index < 0) return@withLock null
            val nextProfile = transform(base[index])
            val updated = base.toMutableList().apply { set(index, nextProfile) }
            _state.value = DeviceStoreState.Ready(updated)
            persistToDisk(updated)
            nextProfile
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

    private suspend fun ensureHydratedLocked(): List<DeviceProfile> {
        if (!hydrated) {
            val loaded = loadFromDisk()
            hydrated = true
            _state.value = DeviceStoreState.Ready(loaded)
            hydratedSignal.complete(Unit)
            return loaded
        }
        return currentDevices()
    }

    private suspend fun loadFromDisk(): List<DeviceProfile> = withContext(ioDispatcher) {
        if (!storageFile.exists()) return@withContext emptyList()
        runCatching {
            val raw = storageFile.readText(StandardCharsets.UTF_8)
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<DeviceProfile>>(raw)
        }.getOrElse { err ->
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.STORAGE,
                event = "devices.load.failed",
                errorKind = DiagnosticErrorKind.IO_SOURCE,
                fields = mapOf("error" to (err.message ?: err::class.java.simpleName)),
            )
            emptyList()
        }
    }

    private suspend fun persistToDisk(devices: List<DeviceProfile>) = withContext(NonCancellable + ioDispatcher) {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmpFile = File(storageFile.parentFile, "${storageFile.name}.tmp")
            val serialized = json.encodeToString(devices)
            tmpFile.writeText(serialized, StandardCharsets.UTF_8)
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
        }.onFailure { err ->
            diagnostics.record(
                level = DiagnosticLevel.ERROR,
                stage = DiagnosticStage.STORAGE,
                event = "devices.save.failed",
                errorKind = DiagnosticErrorKind.IO_SOURCE,
                fields = mapOf("error" to (err.message ?: err::class.java.simpleName)),
            )
        }
    }
}
