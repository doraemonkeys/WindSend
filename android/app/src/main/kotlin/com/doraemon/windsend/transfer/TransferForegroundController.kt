package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ProcessForegroundState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch

/**
 * Semantic origin of an active transfer used to decide whether to promote immediately to a
 * foreground service or allow a brief flicker-free grace window for instant transfers.
 */
enum class TransferStartKind {
    CLIPBOARD_IMAGE,
    FILE_UPLOAD,
    FOLDER_UPLOAD,
    DOWNLOAD,
}

/**
 * Governs on-demand promotion and teardown of [TransferForegroundService].
 *
 * Design rationale:
 * - Instant clipboard images and tiny LAN files (< 4 MiB, < 5 files, completing within 800 ms)
 *   never spawn a foreground service at all, eliminating notification flicker and Binder IPC
 *   overhead on high-frequency taps.
 * - Large transfers, bulk multi-file batches, folder uploads, and explicit share background
 *   handoffs promote immediately while the Activity is resumed so Android 12–16 never rejects
 *   delayed background starts with `ForegroundServiceStartNotAllowedException` and temporary
 *   `content://` URI grants are never revoked before `ShareReceiverActivity.finish()`.
 * - Emits [notificationPromptEvents] only when FGS actually promotes while `MainActivity` is
 *   resumed, keeping cold start, clipboard pushes, and `ShareReceiverActivity` completely free
 *   of intrusive permission popups.
 */
class TransferForegroundController(
    private val scope: CoroutineScope,
    private val foregroundState: ProcessForegroundState,
    private val diagnostics: DiagnosticRecorder,
    private val startForegroundService: () -> Boolean,
    private val stopForegroundService: () -> Unit,
    private val shortTransferGraceMs: Long = SHORT_TRANSFER_GRACE_MS,
    private val immediateFgsBytes: Long = IMMEDIATE_FGS_BYTES,
    private val immediateFgsFileCount: Int = IMMEDIATE_FGS_FILE_COUNT,
) : TransferExecutionObserver {
    private val lock = Any()
    private var latestActive: Map<String, ActiveTransferState> = emptyMap()
    private var fgsActive: Boolean = false
    private var pendingGraceJob: Job? = null

    private val _notificationPromptEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val notificationPromptEvents: SharedFlow<Unit> = _notificationPromptEvents.asSharedFlow()

    val isForegroundServiceActive: Boolean
        get() = synchronized(lock) { fgsActive }

    override fun onActiveTransfersChanged(activeTransfers: Map<String, ActiveTransferState>) {
        var shouldStop = false
        var promoteReason: String? = null
        var shouldScheduleGrace = false

        synchronized(lock) {
            latestActive = activeTransfers
            if (activeTransfers.isEmpty()) {
                pendingGraceJob?.cancel()
                pendingGraceJob = null
                if (fgsActive) {
                    fgsActive = false
                    shouldStop = true
                }
            } else if (!fgsActive) {
                if (shouldPromoteImmediately(activeTransfers.values)) {
                    pendingGraceJob?.cancel()
                    pendingGraceJob = null
                    promoteReason = "immediate_threshold"
                } else if (pendingGraceJob?.isActive != true) {
                    shouldScheduleGrace = true
                }
            }
        }

        if (shouldStop) {
            runCatching { stopForegroundService() }
            return
        }
        if (promoteReason != null) {
            tryPromote(reason = promoteReason)
            return
        }
        if (shouldScheduleGrace) {
            scheduleGracePromotion()
        }
    }

    /**
     * Immediately promotes (or refreshes) [TransferForegroundService] with an explicit promotion
     * action (such as `retainSharedUriPermissions`) before `ShareReceiverActivity` leaves foreground
     * or finishes.
     *
     * Runs [promoteAction] even if the service is already active so temporary `content://` read
     * grants are always delivered to the running service before the share Activity closes.
     */
    fun promoteForBackgroundHandoff(
        reason: String = "share_background_handoff",
        promoteAction: () -> Boolean,
    ): Boolean {
        val wasAlreadyActive = synchronized(lock) {
            pendingGraceJob?.cancel()
            pendingGraceJob = null
            fgsActive
        }
        val started = runCatching { promoteAction() }.getOrDefault(false)
        if (!started) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.handoff_failed",
                fields = mapOf(
                    "reason" to reason,
                    "alreadyActive" to wasAlreadyActive.toString(),
                ),
            )
            return false
        }
        val shouldStopImmediately = synchronized(lock) {
            if (latestActive.isEmpty()) {
                fgsActive = false
                true
            } else {
                fgsActive = true
                false
            }
        }
        if (shouldStopImmediately) {
            runCatching { stopForegroundService() }
            return false
        }
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer_fgs.promoted",
            fields = mapOf(
                "reason" to reason,
                "alreadyActive" to wasAlreadyActive.toString(),
            ),
        )
        return true
    }

    /**
     * Safety-net hook invoked from `Activity.onUserLeaveHint()` so even a sub-800ms in-progress
     * transfer promotes while the Activity is still transitioning out of foreground.
     */
    fun onUserLeavingForeground() {
        val needsPromotion = synchronized(lock) {
            if (latestActive.isNotEmpty() && !fgsActive) {
                pendingGraceJob?.cancel()
                pendingGraceJob = null
                true
            } else {
                false
            }
        }
        if (needsPromotion) {
            tryPromote(reason = "user_leaving_foreground")
        }
    }

    private fun scheduleGracePromotion() {
        synchronized(lock) {
            if (pendingGraceJob?.isActive == true || fgsActive || latestActive.isEmpty()) return
            pendingGraceJob = scope.launch {
                delay(shortTransferGraceMs)
                val stillNeeds = synchronized(lock) {
                    pendingGraceJob = null
                    latestActive.isNotEmpty() && !fgsActive
                }
                if (stillNeeds) {
                    tryPromote(reason = "grace_elapsed")
                }
            }
        }
    }

    private fun tryPromote(reason: String) {
        if (!foregroundState.isAnyActivityForeground) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.promote_skipped_background",
                fields = mapOf("reason" to reason),
            )
            return
        }
        val started = runCatching { startForegroundService() }.getOrDefault(false)
        if (!started) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.promote_failed",
                fields = mapOf("reason" to reason),
            )
            return
        }

        val shouldStopImmediately = synchronized(lock) {
            if (latestActive.isEmpty()) {
                fgsActive = false
                true
            } else {
                fgsActive = true
                false
            }
        }
        if (shouldStopImmediately) {
            runCatching { stopForegroundService() }
            return
        }

        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = "transfer_fgs.promoted",
            fields = mapOf("reason" to reason),
        )
        if (foregroundState.isMainActivityResumed) {
            _notificationPromptEvents.tryEmit(Unit)
        }
    }

    private fun shouldPromoteImmediately(transfers: Collection<ActiveTransferState>): Boolean {
        return transfers.any { transfer ->
            transfer.startKind == TransferStartKind.FOLDER_UPLOAD ||
                transfer.totalBytes >= immediateFgsBytes ||
                transfer.totalFiles >= immediateFgsFileCount
        }
    }

    companion object {
        const val SHORT_TRANSFER_GRACE_MS: Long = 800L
        const val IMMEDIATE_FGS_BYTES: Long = 4L * 1024L * 1024L
        const val IMMEDIATE_FGS_FILE_COUNT: Int = 5
    }
}
