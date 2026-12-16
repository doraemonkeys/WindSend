package com.doraemon.windsend.sync

import com.doraemon.windsend.protocol.device.DeviceProfile

internal enum class SyncPlacement { CURRENT, COVERED }

internal data class SyncDestination(val deviceId: String, val placement: SyncPlacement)

/** One visit to continuous sync, including any screens opened above it. */
internal class ClipboardSyncPage(initiallyPaused: Boolean = false) {
    @Volatile var isPausedByUser = initiallyPaused
        @Synchronized set(value) {
            field = value
            // Manual timeline copies remain available while paused, but earlier work is retired.
            if (value && clipboardAccess != null) replaceAccess(SyncClipboardVisit())
        }

    @Volatile var clipboardAccess: SyncClipboardVisit? = SyncClipboardVisit()
        private set

    @Synchronized
    fun show(placement: SyncPlacement) {
        when (placement) {
            SyncPlacement.CURRENT -> if (clipboardAccess == null) replaceAccess(SyncClipboardVisit())
            SyncPlacement.COVERED -> replaceAccess(null)
        }
    }

    private fun replaceAccess(next: SyncClipboardVisit?) {
        val previous = clipboardAccess
        clipboardAccess = next
        previous?.end()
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
        if (destination != null) {
            owner?.page?.show(destination.placement)
            if (destination.placement == SyncPlacement.COVERED) owner?.controller?.onScreenBackgrounded()
        }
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
