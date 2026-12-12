package com.doraemon.windsend.platform

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.view.inspector.WindowInspector
import androidx.annotation.MainThread
import kotlinx.coroutines.CancellationException

internal sealed interface PrimaryClipMetadata {
    data class Timestamped(val timestampMillis: Long) : PrimaryClipMetadata
    data object Empty : PrimaryClipMetadata
    enum class Unavailable : PrimaryClipMetadata {
        NO_FOCUS, DEVICE_LOCKED, INVALID_TIMESTAMP, MISSING_DESCRIPTION, READ_FAILED,
    }
}

@MainThread
internal fun Context.readPrimaryClipMetadata(manager: ClipboardManager): PrimaryClipMetadata =
    readPrimaryClipMetadata(
        descriptionTimestamp = { manager.primaryClipDescription?.timestamp },
        focusAllowsRead = {
            // Activity lifecycle alone cannot distinguish an unfocused split-screen window
            // from an app-owned dialog that still holds input focus.
            Build.VERSION.SDK_INT < Build.VERSION_CODES.Q ||
                WindowInspector.getGlobalWindowViews().any { it.hasWindowFocus() }
        },
        isDeviceLocked = { checkNotNull(getSystemService(KeyguardManager::class.java)).isDeviceLocked },
        hasPrimaryClip = manager::hasPrimaryClip,
    )

internal inline fun readPrimaryClipMetadata(
    descriptionTimestamp: () -> Long?,
    focusAllowsRead: () -> Boolean,
    isDeviceLocked: () -> Boolean,
    hasPrimaryClip: () -> Boolean,
): PrimaryClipMetadata = try {
    val timestamp = descriptionTimestamp()
    when {
        timestamp != null && timestamp > 0L -> PrimaryClipMetadata.Timestamped(timestamp)
        timestamp != null -> PrimaryClipMetadata.Unavailable.INVALID_TIMESTAMP
        // Android also returns null and false when access is denied. Only probe for
        // emptiness when the description is absent and the window can read it.
        !focusAllowsRead() -> PrimaryClipMetadata.Unavailable.NO_FOCUS
        isDeviceLocked() -> PrimaryClipMetadata.Unavailable.DEVICE_LOCKED
        hasPrimaryClip() -> PrimaryClipMetadata.Unavailable.MISSING_DESCRIPTION
        else -> PrimaryClipMetadata.Empty
    }
} catch (err: CancellationException) {
    throw err
} catch (_: RuntimeException) {
    PrimaryClipMetadata.Unavailable.READ_FAILED
}
