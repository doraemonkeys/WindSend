package com.doraemon.windsend.platform

import android.app.KeyguardManager
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import androidx.annotation.MainThread
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull

internal sealed interface PrimaryClipMetadata {
    data class Timestamped(val timestampMillis: Long) : PrimaryClipMetadata
    data object Empty : PrimaryClipMetadata
    enum class Unavailable : PrimaryClipMetadata {
        NO_FOCUS, DEVICE_LOCKED, INVALID_TIMESTAMP, MISSING_DESCRIPTION, READ_FAILED,
    }
}

@MainThread
internal fun Context.readPrimaryClipMetadata(
    manager: ClipboardManager,
    windowFocus: () -> WindowFocus,
): PrimaryClipMetadata =
    readPrimaryClipMetadata(
        descriptionTimestamp = { manager.primaryClipDescription?.timestamp },
        focusAllowsRead = { Build.VERSION.SDK_INT < Build.VERSION_CODES.Q || windowFocus() == WindowFocus.FOCUSED },
        isDeviceLocked = { checkNotNull(getSystemService(KeyguardManager::class.java)).isDeviceLocked },
        hasPrimaryClip = manager::hasPrimaryClip,
    )

private const val FOCUS_GRACE_MS = 1_000L
private const val FOCUS_CHECK_INTERVAL_MS = 50L

@MainThread
internal suspend fun readMetadataForPublication(
    read: () -> PrimaryClipMetadata,
    windowFocus: () -> WindowFocus,
    onFocusWait: (WindowFocus, Long) -> Unit,
): PrimaryClipMetadata {
    val initial = read()
    if (initial != PrimaryClipMetadata.Unavailable.NO_FOCUS) return initial

    // Window transitions can replace the whole view tree. Poll only local window state,
    // never ClipboardService, and don't keep a pending write alive in the background.
    val started = TimeSource.Monotonic.markNow()
    val focus = try {
        withTimeoutOrNull(FOCUS_GRACE_MS) {
            var state = windowFocus()
            while (state == WindowFocus.UNFOCUSED) {
                delay(FOCUS_CHECK_INTERVAL_MS)
                state = windowFocus()
            }
            state
        } ?: WindowFocus.UNFOCUSED
    } catch (err: CancellationException) {
        throw err
    } catch (_: RuntimeException) {
        return PrimaryClipMetadata.Unavailable.READ_FAILED
    }
    onFocusWait(focus, started.elapsedNow().inWholeMilliseconds)

    // A newer clip may have appeared while suspended. Only a fresh snapshot can
    // authorize the write, still compared against the original gesture.
    return if (focus == WindowFocus.FOCUSED) read() else initial
}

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
