package com.doraemon.windsend.transfer

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.platform.ProcessForegroundState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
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
    private val startForegroundService: (uriStrings: List<String>) -> Boolean,
    private val stopForegroundService: () -> Unit,
    private val currentSession: () -> ForegroundTransferSession?,
    private val shortTransferGraceMs: Long = SHORT_TRANSFER_GRACE_MS,
    private val immediateFgsBytes: Long = IMMEDIATE_FGS_BYTES,
    private val immediateFgsFileCount: Int = IMMEDIATE_FGS_FILE_COUNT,
) {
    // Serialize Android requests with their decisions. This lock is never needed for progress,
    // admission or cancellation. The registry releases its own lock before notifying us.
    private val serviceLock = Any()
    private var service: ServiceState = ServiceState.Idle

    private sealed class ServiceState(val sessionId: String?) {
        object Idle : ServiceState(null)
        class Waiting(sessionId: String, val timer: Job) : ServiceState(sessionId)
        class Running(sessionId: String, val grantedUris: Set<String>) : ServiceState(sessionId)
    }

    private val _notificationPromptEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val notificationPromptEvents: SharedFlow<Unit> = _notificationPromptEvents.asSharedFlow()

    val isForegroundServiceActive: Boolean
        get() = synchronized(serviceLock) { service is ServiceState.Running }

    // A callback may arrive after another transfer has started or finished. Only the current
    // membership matters, and the read must be ordered with the resulting service request.
    fun onTransferLifecycleChanged(): Unit = synchronized(serviceLock) {
        val session = reconcileSession() ?: return
        val state = service
        when {
            state is ServiceState.Running -> refreshIfNeeded(session, state, "concurrent_upload_uri_grant")
            shouldPromoteImmediately(session.transfers) -> promote(session, "immediate_threshold")
            state == ServiceState.Idle -> scheduleGrace(session.sessionId)
            else -> Unit
        }
    }

    /** Keep the explicit grant synchronous so the share Activity can safely decide whether to finish. */
    fun promoteForBackgroundHandoff(
        reason: String = "share_background_handoff",
        grantedUriStrings: List<String> = emptyList(),
        promoteAction: () -> Boolean,
    ): Boolean = synchronized(serviceLock) {
        val session = reconcileSession() ?: return false
        val alreadyActive = service is ServiceState.Running
        // Even a running service needs the finishing Activity's temporary read grants.
        val started = runCatching { promoteAction() }.getOrDefault(false)
        if (started && !recordStart(session, grantedUriStrings)) return false
        diagnostics.record(
            level = if (started) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = if (started) "transfer_fgs.promoted" else "transfer_fgs.handoff_failed",
            sessionId = session.sessionId,
            fields = mapOf("reason" to reason, "alreadyActive" to alreadyActive.toString()),
        )
        started
    }

    /** onUserLeaveHint is the last chance to start or forward grants while still in foreground. */
    fun onUserLeavingForeground(): Unit = synchronized(serviceLock) {
        val session = reconcileSession() ?: return
        when (val state = service) {
            is ServiceState.Running -> refreshIfNeeded(session, state, "user_leaving_uri_grant_refresh")
            else -> promote(session, "user_leaving_foreground")
        }
    }

    private fun reconcileSession(): ForegroundTransferSession? {
        val session = currentSession()
        val previous = service
        if (previous.sessionId == session?.sessionId) return session

        service = ServiceState.Idle
        when (previous) {
            is ServiceState.Waiting -> previous.timer.cancel()
            is ServiceState.Running -> {
                stopService(previous.sessionId)
                // Binder may block long enough for the replacement transfer to finish too.
                return currentSession()
            }
            ServiceState.Idle -> Unit
        }
        return session
    }

    private fun scheduleGrace(sessionId: String) {
        val timer = scope.launch(start = CoroutineStart.LAZY) {
            delay(shortTransferGraceMs)
            synchronized(serviceLock) {
                // A cancelled timer can already be waiting for the lock when a new window begins.
                if ((service as? ServiceState.Waiting)?.timer !== coroutineContext[Job]) return@launch
                service = ServiceState.Idle
                val session = currentSession() ?: return@launch
                if (session.sessionId == sessionId) promote(session, "grace_elapsed")
            }
        }
        service = ServiceState.Waiting(sessionId, timer)
        timer.start()
    }

    private fun refreshIfNeeded(
        session: ForegroundTransferSession,
        running: ServiceState.Running,
        reason: String,
    ) {
        if (session.retainedUris.any { it !in running.grantedUris }) promote(session, reason)
    }

    private fun promote(session: ForegroundTransferSession, reason: String) {
        val refreshing = service is ServiceState.Running
        val operation = if (refreshing) "uri_grant_refresh" else "promote"
        if (!foregroundState.isAnyActivityForeground) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.${operation}_skipped_background",
                sessionId = session.sessionId,
                fields = mapOf("reason" to reason),
            )
            return
        }
        val started = runCatching { startForegroundService(session.retainedUris) }.getOrDefault(false)
        if (!started) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.${operation}_failed",
                sessionId = session.sessionId,
                fields = mapOf("reason" to reason),
            )
            return
        }
        if (!recordStart(session, session.retainedUris)) return
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = if (refreshing) "transfer_fgs.uri_grants_refreshed" else "transfer_fgs.promoted",
            sessionId = session.sessionId,
            fields = mapOf("reason" to reason, "grantedUriCount" to session.retainedUris.size.toString()),
        )
        if (!refreshing && foregroundState.isMainActivityResumed) _notificationPromptEvents.tryEmit(Unit)
    }

    private fun recordStart(session: ForegroundTransferSession, grantedUris: List<String>): Boolean {
        (service as? ServiceState.Waiting)?.timer?.cancel()
        // Transfers can finish while Binder is in flight. Never carry grants or prompt eligibility
        // across an idle gap, even if another upload has already replaced the previous one.
        if (currentSession()?.sessionId != session.sessionId) {
            service = ServiceState.Idle
            stopService(session.sessionId)
            return false
        }
        val previousGrants = (service as? ServiceState.Running)?.grantedUris.orEmpty()
        service = ServiceState.Running(session.sessionId, previousGrants + grantedUris)
        return true
    }

    private fun stopService(sessionId: String?) {
        val requested = runCatching { stopForegroundService() }.isSuccess
        diagnostics.record(
            level = if (requested) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = if (requested) "transfer_fgs.stop_requested" else "transfer_fgs.stop_failed",
            sessionId = sessionId,
        )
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
