package com.doraemon.windsend.sync

import com.doraemon.windsend.protocol.device.DeviceProfile

internal enum class SyncPlacement { CURRENT, COVERED }

internal data class SyncDestination(val deviceId: String, val placement: SyncPlacement)

/** One visit to continuous sync, including any screens opened above it. */
internal class ClipboardSyncPage(initiallyPaused: Boolean = false) {
    @Volatile var isPausedByUser = initiallyPaused

    // An image may finish staging after a round trip through history. Returning must
    // never reauthorize a write that started before the user left the sync screen.
    class ClipboardAccess
    @Volatile var clipboardAccess: ClipboardAccess? = ClipboardAccess()
        private set

    fun show(placement: SyncPlacement) {
        clipboardAccess = when (placement) {
            SyncPlacement.CURRENT -> clipboardAccess ?: ClipboardAccess()
            SyncPlacement.COVERED -> null
        }
    }
}

/**
 * MainActivity owns one working page. Its intent can exist before device hydration
 * or behind a restored history screen, without opening a transport or touching the clipboard.
 */
internal class ClipboardSyncStore(
    private val resolveDevice: (String) -> DeviceProfile?,
    private val createController: (DeviceProfile, ClipboardSyncPage) -> ClipboardSyncController,
) {
    private class Owner(val deviceId: String, val page: ClipboardSyncPage) {
        var controller: ClipboardSyncController? = null
    }

    private var owner: Owner? = null

    val pausedDeviceId: String?
        @Synchronized get() = owner?.takeIf { it.page.isPausedByUser }?.deviceId

    @Synchronized
    fun present(destination: SyncDestination?, restoredPausedDeviceId: String? = null) {
        if (owner?.deviceId != destination?.deviceId) {
            owner?.controller?.dispose()
            owner = destination?.let {
                Owner(it.deviceId, ClipboardSyncPage(initiallyPaused = it.deviceId == restoredPausedDeviceId))
            }
        }
        if (destination != null) owner?.page?.show(destination.placement)
    }

    @Synchronized
    fun acquire(deviceId: String): ClipboardSyncController? {
        // AnimatedContent can still compose the outgoing page after the user exited.
        val current = owner?.takeIf { it.deviceId == deviceId && it.page.clipboardAccess != null } ?: return null
        val profile = resolveDevice(deviceId) ?: return null
        current.controller?.let {
            it.updateDevice(profile)
            return it
        }
        return createController(profile, current.page).also {
            current.controller = it
            it.startIfNeeded()
        }
    }

    @Synchronized
    fun closeForDevice(deviceId: String) {
        if (owner?.deviceId == deviceId) present(null)
    }

    @Synchronized
    fun updateDeviceIfActive(profile: DeviceProfile) {
        owner?.controller?.updateDevice(profile)
    }
}
