package com.doraemon.windsend.runtime

import com.doraemon.windsend.protocol.device.DeviceProfile

/** Only FirstDevice follows list reordering. A missing explicit peer never authorizes another peer. */
sealed class PullSyncTarget(val wirePolicy: String) {
    data object FirstDevice : PullSyncTarget(FIRST_DEVICE)
    data object Disabled : PullSyncTarget(DISABLED)
    data class Specific(val deviceId: String) : PullSyncTarget(SPECIFIC_DEVICE) {
        init {
            require(deviceId.isNotBlank())
        }
    }

    fun resolve(devices: List<DeviceProfile>): DeviceProfile? = when (this) {
        FirstDevice -> devices.firstOrNull()
        Disabled -> null
        is Specific -> devices.firstOrNull { it.id == deviceId }
    }

    companion object {
        private const val FIRST_DEVICE = "FIRST_DEVICE"
        private const val SPECIFIC_DEVICE = "SPECIFIC_DEVICE"
        private const val DISABLED = "DISABLED"

        fun fromPersisted(policy: String?, deviceId: String?): PullSyncTarget = when {
            // Only an untouched preference gets the default. Incomplete records fail closed.
            policy == null && deviceId == null -> FirstDevice
            policy == FIRST_DEVICE && deviceId == null -> FirstDevice
            policy == SPECIFIC_DEVICE && !deviceId.isNullOrBlank() -> Specific(deviceId)
            else -> Disabled
        }
    }
}
