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
    CLIPBOARD_REQUEST,
    CLIPBOARD_IMAGE,
    FILE_UPLOAD,
    FOLDER_UPLOAD,
    DOWNLOAD,
}

/**
 * Owns start requests and the grace window. Only the service can order the last progress
 * post with Android's removal of its notification, so it observes session expiry itself.
 */
class TransferForegroundController(
    private val scope: CoroutineScope,
    private val foregroundState: ProcessForegroundState,
    private val diagnostics: DiagnosticRecorder,
    private val startForegroundService: (sessionId: ForegroundSessionId, candidates: ReadGrantCandidates) -> Boolean,
    private val currentSession: () -> ForegroundTransferSession?,
    private val shortTransferGraceMs: Long = SHORT_TRANSFER_GRACE_MS,
    private val immediateFgsBytes: Long = IMMEDIATE_FGS_BYTES,
    private val immediateFgsFileCount: Int = IMMEDIATE_FGS_FILE_COUNT,
) {
    // Serialize Android requests with their decisions. This lock is never needed for progress,
    // admission or cancellation. The registry releases its own lock before notifying us.
    private val serviceLock = Any()
    private var service: ServiceState = ServiceState.Idle

    private sealed class ServiceState(val sessionId: ForegroundSessionId?) {
        object Idle : ServiceState(null)
        class Waiting(sessionId: ForegroundSessionId, val timer: Job) : ServiceState(sessionId)
        class Requested(sessionId: ForegroundSessionId, val submittedUris: Set<String>) : ServiceState(sessionId)
    }

    private val _notificationPromptEvents = MutableSharedFlow<Unit>(extraBufferCapacity = 4)
    val notificationPromptEvents: SharedFlow<Unit> = _notificationPromptEvents.asSharedFlow()

    val hasStartRequest: Boolean
        get() = synchronized(serviceLock) { service is ServiceState.Requested }

    // A callback may arrive after another transfer has started or finished. Only the current
    // membership matters, and the read must be ordered with the resulting service request.
    fun onTransferLifecycleChanged(): Unit = synchronized(serviceLock) {
        val session = reconcileSession() ?: return
        val state = service
        when {
            state is ServiceState.Requested -> refreshIfNeeded(session, state, "concurrent_upload_uri_grant")
            shouldPromoteImmediately(session.transfers) -> promote(session, "immediate_threshold")
            state == ServiceState.Idle -> scheduleGrace(session.sessionId)
            else -> Unit
        }
    }

    /** Finish the share Activity only if Android accepted this transfer's actual URI intent. */
    fun promoteForBackgroundHandoff(
        transferId: TransferId,
        reason: String = "share_background_handoff",
    ): Boolean = synchronized(serviceLock) {
        val session = reconcileSession() ?: return false
        val candidates = session.readGrantsFor(transferId) ?: return false
        val accepted = request(session, candidates) && recordStart(session, candidates) &&
            currentSession()?.readGrantsFor(transferId) != null
        diagnostics.record(
            level = if (accepted) DiagnosticLevel.DEBUG else DiagnosticLevel.WARN,
            stage = DiagnosticStage.TRANSFER,
            event = if (accepted) "transfer_fgs.handoff_accepted" else "transfer_fgs.handoff_failed",
            sessionId = session.sessionId.value,
            fields = mapOf(
                "reason" to reason,
                "transferId" to transferId.value,
                "uriCount" to candidates.uris.size.toString(),
            ),
        )
        accepted
    }

    /** onUserLeaveHint is the last chance to start or forward grants while still in foreground. */
    fun onUserLeavingForeground(): Unit = synchronized(serviceLock) {
        val session = reconcileSession() ?: return
        when (val state = service) {
            is ServiceState.Requested -> refreshIfNeeded(session, state, "user_leaving_uri_grant_refresh")
            else -> promote(session, "user_leaving_foreground")
        }
    }

    private fun reconcileSession(): ForegroundTransferSession? {
        val session = currentSession()
        val previous = service
        if (previous.sessionId == session?.sessionId) return session

        service = ServiceState.Idle
        if (previous is ServiceState.Waiting) previous.timer.cancel()
        return session
    }

    private fun scheduleGrace(sessionId: ForegroundSessionId) {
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
        requested: ServiceState.Requested,
        reason: String,
    ) {
        val missing = session.pendingReadGrants(requested.submittedUris)
        if (missing.uris.isNotEmpty()) promote(session, reason, missing)
    }

    private fun request(session: ForegroundTransferSession, candidates: ReadGrantCandidates): Boolean =
        runCatching { startForegroundService(session.sessionId, candidates) }.getOrDefault(false)

    private fun promote(
        session: ForegroundTransferSession,
        reason: String,
        candidates: ReadGrantCandidates = session.pendingReadGrants(),
    ) {
        val refreshing = service is ServiceState.Requested
        val operation = if (refreshing) "uri_grant_refresh" else "promote"
        if (!foregroundState.isAnyActivityForeground) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.${operation}_skipped_background",
                sessionId = session.sessionId.value,
                fields = mapOf("reason" to reason),
            )
            return
        }
        // A bare start protects the process but cannot stand in for a rejected read grant.
        val submitted = when {
            request(session, candidates) -> candidates
            !refreshing && candidates.uris.isNotEmpty() && currentSession()?.sessionId == session.sessionId &&
                request(session, ReadGrantCandidates.None) -> ReadGrantCandidates.None
            else -> null
        }
        if (submitted == null) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.TRANSFER,
                event = "transfer_fgs.${operation}_failed",
                sessionId = session.sessionId.value,
                fields = mapOf("reason" to reason),
            )
            return
        }
        if (!recordStart(session, submitted)) return
        val fallback = submitted.uris.isEmpty() && candidates.uris.isNotEmpty()
        diagnostics.record(
            level = if (fallback) DiagnosticLevel.WARN else DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.TRANSFER,
            event = when {
                fallback -> "transfer_fgs.started_without_grants"
                refreshing -> "transfer_fgs.uri_grants_refreshed"
                else -> "transfer_fgs.promoted"
            },
            sessionId = session.sessionId.value,
            fields = mapOf("reason" to reason, "submittedUriCount" to submitted.uris.size.toString()),
        )
        if (!refreshing && foregroundState.isMainActivityResumed) _notificationPromptEvents.tryEmit(Unit)
    }

    private fun recordStart(session: ForegroundTransferSession, submitted: ReadGrantCandidates): Boolean {
        (service as? ServiceState.Waiting)?.timer?.cancel()
        // Transfers can finish while Binder is in flight. Never carry grants or prompt eligibility
        // across an idle gap, even if another upload has already replaced the previous one.
        if (currentSession()?.sessionId != session.sessionId) {
            service = ServiceState.Idle
            return false
        }
        val previous = (service as? ServiceState.Requested)?.submittedUris.orEmpty()
        val submittedUris = if (previous.isEmpty()) submitted.uris else previous + submitted.uris
        service = ServiceState.Requested(session.sessionId, submittedUris)
        return true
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
