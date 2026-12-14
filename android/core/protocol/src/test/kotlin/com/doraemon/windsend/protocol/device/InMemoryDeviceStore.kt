package com.doraemon.windsend.protocol.device

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal class InMemoryDeviceStore(@Volatile var profile: DeviceProfile) : DeviceProfileStore {
    private val mutex = Mutex()
    var updates = 0
        private set

    override fun findById(deviceId: String) = profile.takeIf { it.id == deviceId }

    override suspend fun updateById(
        deviceId: String,
        transform: (DeviceProfile) -> DeviceProfile?,
    ): DeviceProfile? = mutex.withLock {
        val current = findById(deviceId) ?: return@withLock null
        transform(current)?.also {
            profile = it
            updates++
        }
    }
}
