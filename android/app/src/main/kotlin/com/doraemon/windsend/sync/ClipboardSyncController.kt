package com.doraemon.windsend.sync

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.history.TransferHistoryRecorder
import com.doraemon.windsend.io.SavedMediaHandle
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.sync.ClipboardObservationSource
import com.doraemon.windsend.protocol.sync.ClipboardPayload
import com.doraemon.windsend.protocol.sync.ClipboardSnapshot
import com.doraemon.windsend.protocol.sync.ClipboardSyncSession
import com.doraemon.windsend.protocol.sync.ClipboardSyncSessionConfig
import com.doraemon.windsend.protocol.sync.ClipboardSyncSessionState
import com.doraemon.windsend.protocol.sync.ClipboardSyncStatus
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransportConnector
import com.doraemon.windsend.protocol.sync.InboundSyncEvent
import com.doraemon.windsend.protocol.sync.SyncCapabilities
import com.doraemon.windsend.protocol.sync.SyncCloseCode
import com.doraemon.windsend.protocol.sync.SyncProtocolConstants
import com.doraemon.windsend.protocol.sync.SyncQueueEnqueueResult
import com.doraemon.windsend.protocol.sync.TextBundle
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Coordinates one live continuous clipboard sync session for a single paired device.
 *
 * Phase 1 zero-permission strategy:
 * - Observes `ClipboardManager.OnPrimaryClipChangedListener` strictly while the sync screen is
 *   resumed in foreground (zero background polling, zero Shizuku/overlay permission friction).
 * - Primes the clipboard baseline on open without silently pushing stale pre-existing clipboard
 *   contents; returning from another app triggers foreground catch-up for changes made away.
 * - Automatically recovers with a fresh session if the server's 120s detached TTL expired while
 *   backgrounded, while keeping fatal auth/TLS/protocol errors stopped with a Diagnostics link.
 */
internal class ClipboardSyncController(
    initialDevice: DeviceProfile,
    parentScope: CoroutineScope,
    private val localAdapter: ClipboardSyncLocalAdapter,
    private val transportConnectorFactory: () -> ClipboardSyncTransportConnector,
    private val historyRecorder: TransferHistoryRecorder = TransferHistoryRecorder.NoOp,
    private val saveImageHandler: suspend (fileName: String, pngBytes: ByteArray) -> SavedMediaHandle? = { _, _ -> null },
    private val diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
    private val sessionConfig: ClipboardSyncSessionConfig = ClipboardSyncSessionConfig(),
    private val mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val nowEpochMs: () -> Long = System::currentTimeMillis,
    private val page: ClipboardSyncPage = ClipboardSyncPage(),
) {
    private val controllerScope = CoroutineScope(SupervisorJob(parentScope.coroutineContext[Job]) + Dispatchers.Default)
    private val lifecycleMutex = Mutex()
    private val captureMutex = Mutex()
    private val disposed = AtomicBoolean(false)
    private val itemSeq = AtomicLong(0L)

    @Volatile private var currentDevice: DeviceProfile = initialDevice
    @Volatile private var isScreenForeground: Boolean = false
    @Volatile private var isWindowFocused: Boolean = false
    @Volatile private var baselinePrimed: Boolean = false
    @Volatile private var needsCatchUpOnFocus: Boolean = false
    private val isPausedByUser: Boolean get() = page.isPausedByUser
    @Volatile private var activeSession: ClipboardSyncSession? = null
    private var stateCollectJob: Job? = null
    private var unsubscribeForegroundWatcher: (() -> Unit)? = null
    private var lastObservedSessionStatus: ClipboardSyncStatus? = null

    private val _uiState = MutableStateFlow(
        ClipboardSyncUiState(
            deviceId = initialDevice.id,
            deviceName = initialDevice.name,
            deviceAuthority = initialDevice.displayAuthority,
            phase = if (isPausedByUser) ClipboardSyncUiPhase.PAUSED else ClipboardSyncUiPhase.CONNECTING,
            closeCode = if (isPausedByUser) SyncCloseCode.USER_STOPPED else null,
        ),
    )
    val uiState: StateFlow<ClipboardSyncUiState> = _uiState.asStateFlow()

    fun startIfNeeded() {
        if (disposed.get() || isPausedByUser) return
        controllerScope.launch {
            lifecycleMutex.withLock {
                if (disposed.get() || activeSession != null || isPausedByUser) return@withLock
                // Prime baseline without emitting pre-existing clipboard content (privacy + least surprise).
                baselinePrimed = localAdapter.primeBaseline(maxImageBytes = SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES)
                appendStatusNotice(SyncStatusNoticeKind.SESSION_OPENED)
                spawnSessionLocked()
                if (isScreenForeground) {
                    attachForegroundWatcherLocked()
                }
            }
        }
    }

    fun updateDevice(device: DeviceProfile) {
        if (device.id != currentDevice.id) return
        currentDevice = device
        _uiState.update {
            it.copy(
                deviceName = device.name,
                deviceAuthority = device.displayAuthority,
            )
        }
    }

    fun onScreenResumed(hasWindowFocus: Boolean = true) {
        if (disposed.get()) return
        isScreenForeground = true
        isWindowFocused = hasWindowFocus
        // Lifecycle callbacks received while paused must not run against a later manual restart.
        if (isPausedByUser) return
        controllerScope.launch {
            var shouldCatchUp = false
            lifecycleMutex.withLock {
                if (disposed.get() || isPausedByUser || !isScreenForeground) return@withLock
                ensureForegroundSessionLocked(hasWindowFocus)
                attachForegroundWatcherLocked()
                // On Android 10+, primaryClip returns null during ON_RESUME until window focus
                // arrives; defer catch-up until hasWindowFocus is true to avoid silent drops.
                if (hasWindowFocus) {
                    shouldCatchUp = consumeCatchUpOrPrimeLocked()
                }
            }
            if (shouldCatchUp) {
                runLocalClipboardCapture(ClipboardObservationSource.FOREGROUND_CATCH_UP)
            }
        }
    }

    fun onWindowFocusChanged(hasWindowFocus: Boolean) {
        if (disposed.get()) return
        val lostFocus = isWindowFocused && !hasWindowFocus
        isWindowFocused = hasWindowFocus
        if (lostFocus && !isPausedByUser && isScreenForeground) {
            needsCatchUpOnFocus = true
        }
        if (!hasWindowFocus || isPausedByUser) return
        controllerScope.launch {
            var shouldCatchUp = false
            lifecycleMutex.withLock {
                if (disposed.get() || isPausedByUser || !isScreenForeground || !isWindowFocused) return@withLock
                ensureForegroundSessionLocked(hasWindowFocus = true)
                attachForegroundWatcherLocked()
                shouldCatchUp = consumeCatchUpOrPrimeLocked()
            }
            if (shouldCatchUp) {
                runLocalClipboardCapture(ClipboardObservationSource.FOREGROUND_CATCH_UP)
            }
        }
    }

    fun onScreenBackgrounded() {
        isScreenForeground = false
        isWindowFocused = false
        if (!isPausedByUser && !disposed.get()) {
            needsCatchUpOnFocus = true
        }
        controllerScope.launch {
            lifecycleMutex.withLock {
                if (!isScreenForeground) {
                    detachForegroundWatcherLocked()
                }
            }
        }
    }

    private suspend fun ensureForegroundSessionLocked(hasWindowFocus: Boolean) {
        val current = activeSession
        val currentState = current?.state?.value
        if (current == null) {
            if (hasWindowFocus && !baselinePrimed) {
                baselinePrimed = localAdapter.primeBaseline(maxImageBytes = SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES)
            }
            appendStatusNotice(SyncStatusNoticeKind.SESSION_OPENED)
            spawnSessionLocked()
        } else if (currentState != null &&
            currentState.status == ClipboardSyncStatus.CLOSED &&
            currentState.closeCode?.allowsFreshSessionRecovery == true
        ) {
            appendStatusNotice(
                kind = SyncStatusNoticeKind.SESSION_EXPIRED_RECOVERING,
                closeCode = currentState.closeCode,
            )
            spawnSessionLocked()
        }
    }

    private suspend fun consumeCatchUpOrPrimeLocked(): Boolean {
        if (needsCatchUpOnFocus) {
            needsCatchUpOnFocus = false
            return true
        }
        if (!baselinePrimed) {
            baselinePrimed = localAdapter.primeBaseline(maxImageBytes = effectiveMaxImageBytes())
        }
        return false
    }

    fun toggleRunning(shouldRun: Boolean) {
        if (disposed.get()) return
        // The task can be saved before asynchronous transport teardown even starts.
        page.isPausedByUser = !shouldRun
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.user.running_requested",
            sessionId = activeSession?.sessionId,
            deviceId = currentDevice.id,
            fields = mapOf("run" to shouldRun.toString()),
        )
        // Queue on the lifecycle mutex in tap order, even when closing a transport suspends.
        controllerScope.launch(start = CoroutineStart.UNDISPATCHED) {
            lifecycleMutex.withLock {
                if (disposed.get()) return@withLock
                needsCatchUpOnFocus = false
                if (shouldRun) {
                    if (isPausedByUser) return@withLock
                    baselinePrimed = localAdapter.primeBaseline(maxImageBytes = effectiveMaxImageBytes())
                    appendStatusNotice(SyncStatusNoticeKind.SESSION_RESUMED)
                    spawnSessionLocked()
                    if (isScreenForeground) {
                        attachForegroundWatcherLocked()
                    }
                } else {
                    detachForegroundWatcherLocked()
                    closeActiveSessionLocked(SyncCloseCode.USER_STOPPED)
                    appendStatusNotice(SyncStatusNoticeKind.SESSION_PAUSED)
                    _uiState.update {
                        it.copy(
                            phase = ClipboardSyncUiPhase.PAUSED,
                            closeCode = SyncCloseCode.USER_STOPPED,
                        )
                    }
                }
            }
        }
    }

    fun reconnectNow() {
        if (disposed.get() || isPausedByUser) return
        val session = activeSession
        controllerScope.launch {
            lifecycleMutex.withLock {
                if (disposed.get() || isPausedByUser || activeSession !== session) return@withLock
                if (session == null || session.state.value.status == ClipboardSyncStatus.CLOSED) {
                    appendStatusNotice(SyncStatusNoticeKind.SESSION_RESUMED)
                    spawnSessionLocked()
                    if (isScreenForeground) {
                        attachForegroundWatcherLocked()
                    }
                } else {
                    session.reconnectNow()
                }
            }
        }
    }

    suspend fun sendManualText(rawText: String): ManualTextSendOutcome {
        val text = rawText.trim()
        if (text.isEmpty()) return ManualTextSendOutcome.Empty
        if (disposed.get() || isPausedByUser) return ManualTextSendOutcome.SessionNotRunning
        val session = activeSession ?: return ManualTextSendOutcome.SessionNotRunning
        if (session.state.value.status == ClipboardSyncStatus.CLOSED) {
            return ManualTextSendOutcome.SessionNotRunning
        }
        val payload = ClipboardPayload.Text(TextBundle(plainText = text, html = null))
        val fingerprint = payload.fingerprint()
        val snapshot = ClipboardSnapshot(
            payload = payload,
            fingerprint = fingerprint,
            observedAtEpochMs = nowEpochMs(),
            source = ClipboardObservationSource.MANUAL_INPUT,
        )
        return when (val result = enqueueAndRecordOutgoing(session, snapshot)) {
            is SyncQueueEnqueueResult.Accepted -> {
                // Mirror locally best-effort AFTER enqueue succeeds so Android's ~1 MiB Binder
                // clipboard limit never blocks sending larger valid text (up to 8 MiB) to desktop
                // and rejected sends never overwrite the local clipboard.
                val mirrored = localAdapter.mirrorManualTextSuppressed(text)
                ManualTextSendOutcome.Sent(mirroredToLocalClipboard = mirrored)
            }

            is SyncQueueEnqueueResult.Rejected -> ManualTextSendOutcome.Rejected(result.kind)
        }
    }

    suspend fun sendCurrentClipboard(): ManualClipboardPushOutcome {
        if (disposed.get() || isPausedByUser) return ManualClipboardPushOutcome.SessionNotRunning
        val session = activeSession ?: return ManualClipboardPushOutcome.SessionNotRunning
        if (session.state.value.status == ClipboardSyncStatus.CLOSED) {
            return ManualClipboardPushOutcome.SessionNotRunning
        }

        return captureMutex.withLock {
            when (
                val captured = localAdapter.captureLocalChange(
                    source = ClipboardObservationSource.MANUAL_CLIPBOARD_PUSH,
                    maxImageBytes = effectiveMaxImageBytes(),
                )
            ) {
                is LocalClipboardCapture.Captured -> {
                    when (val result = enqueueAndRecordOutgoing(session, captured.snapshot)) {
                        is SyncQueueEnqueueResult.Accepted -> {
                            when (captured.snapshot.payload) {
                                is ClipboardPayload.Text -> ManualClipboardPushOutcome.SentText
                                is ClipboardPayload.ImagePng -> ManualClipboardPushOutcome.SentImage
                            }
                        }

                        is SyncQueueEnqueueResult.Rejected -> {
                            ManualClipboardPushOutcome.Rejected(result.kind)
                        }
                    }
                }

                LocalClipboardCapture.Empty -> ManualClipboardPushOutcome.Empty
                LocalClipboardCapture.Unsupported -> ManualClipboardPushOutcome.UnsupportedContent
                LocalClipboardCapture.AppWrite, LocalClipboardCapture.Unchanged -> ManualClipboardPushOutcome.Empty
                is LocalClipboardCapture.TooLarge -> ManualClipboardPushOutcome.ImageTooLarge(captured.maxBytes)
                is LocalClipboardCapture.Failed -> ManualClipboardPushOutcome.Failed(captured.message)
            }
        }
    }

    suspend fun copyTimelineItem(item: ClipboardSyncTimelineItem.EventItem): Boolean {
        val payload = item.payload ?: return false
        return localAdapter.copyTimelinePayloadSuppressed(payload)
    }

    suspend fun saveImageItem(item: ClipboardSyncTimelineItem.EventItem): SavedMediaHandle? {
        val image = item.payload as? ClipboardPayload.ImagePng ?: return null
        val fileName = "windsend_sync_${item.createdAtEpochMs}.png"
        return runCatching { saveImageHandler(fileName, image.bytes) }.getOrNull()
    }

    fun removeTimelineItem(itemId: String) {
        _uiState.update { state ->
            state.copy(timeline = state.timeline.filterNot { it.id == itemId })
        }
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        controllerScope.launch {
            lifecycleMutex.withLock {
                detachForegroundWatcherLocked()
                closeActiveSessionLocked(SyncCloseCode.NORMAL)
                localAdapter.clearEchoState()
            }
            controllerScope.cancel()
        }
    }

    private suspend fun spawnSessionLocked() {
        closeActiveSessionLocked(SyncCloseCode.NORMAL)
        lastObservedSessionStatus = null

        if (disposed.get() || isPausedByUser) return
        val session = ClipboardSyncSession(
            deviceId = currentDevice.id,
            scope = controllerScope,
            transportConnector = transportConnectorFactory(),
            onInboundEvent = ::handleInboundEvent,
            localCapabilities = SyncCapabilities.defaultV1(),
            config = sessionConfig,
            diagnostics = diagnostics,
        )
        activeSession = session
        _uiState.update {
            it.copy(
                sessionId = session.sessionId,
                phase = ClipboardSyncUiPhase.CONNECTING,
                closeCode = null,
                lastErrorKind = null,
                lastErrorMessage = null,
            )
        }
        stateCollectJob = controllerScope.launch {
            session.state.collect { sessionState ->
                if (activeSession === session) {
                    applySessionState(sessionState)
                }
            }
        }
        session.start()
    }

    private suspend fun closeActiveSessionLocked(closeCode: SyncCloseCode) {
        val existing = activeSession
        activeSession = null
        stateCollectJob?.cancel()
        stateCollectJob = null
        if (existing != null) {
            runCatching { existing.close(closeCode = closeCode) }
        }
    }

    private suspend fun attachForegroundWatcherLocked() {
        if (unsubscribeForegroundWatcher != null || isPausedByUser || disposed.get() || page.clipboardAccess == null) return
        val unsub = withContext(mainDispatcher) {
            localAdapter.observeForegroundChanges {
                if (!disposed.get() && isScreenForeground && !isPausedByUser && page.clipboardAccess != null) {
                    controllerScope.launch {
                        runLocalClipboardCapture(ClipboardObservationSource.FOREGROUND_WATCHER)
                    }
                }
            }
        }
        unsubscribeForegroundWatcher = unsub
    }

    private suspend fun detachForegroundWatcherLocked() {
        val unsub = unsubscribeForegroundWatcher ?: return
        unsubscribeForegroundWatcher = null
        withContext(mainDispatcher) {
            runCatching { unsub() }
        }
    }

    private suspend fun runLocalClipboardCapture(source: ClipboardObservationSource) {
        if (disposed.get() || isPausedByUser) return
        val session = activeSession ?: return
        if (session.state.value.status == ClipboardSyncStatus.CLOSED) return

        captureMutex.withLock {
            if (page.clipboardAccess == null || !canSync(session)) return
            when (
                val captured = localAdapter.captureLocalChange(
                    source = source,
                    maxImageBytes = effectiveMaxImageBytes(),
                )
            ) {
                is LocalClipboardCapture.Captured -> {
                    // The adapter has committed this external revision. A temporary visit
                    // must not lose it, but an explicitly stopped session cannot send it.
                    if (!canSync(session)) return
                    val result = enqueueAndRecordOutgoing(session, captured.snapshot)
                    if (result is SyncQueueEnqueueResult.Accepted &&
                        source == ClipboardObservationSource.FOREGROUND_CATCH_UP
                    ) {
                        appendStatusNotice(SyncStatusNoticeKind.FOREGROUND_CATCH_UP_CAPTURED)
                    }
                }

                is LocalClipboardCapture.TooLarge -> {
                    appendStatusNotice(
                        kind = SyncStatusNoticeKind.OUTBOUND_REJECTED,
                        rejectionKind = com.doraemon.windsend.protocol.sync.SyncQueueRejectionKind.PAYLOAD_TOO_LARGE,
                    )
                }

                LocalClipboardCapture.AppWrite -> diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.capture.skipped_app_write",
                    sessionId = session.state.value.sessionId,
                    deviceId = currentDevice.id,
                    fields = mapOf("source" to source.name),
                )
                LocalClipboardCapture.Empty,
                LocalClipboardCapture.Unchanged,
                LocalClipboardCapture.Unsupported,
                is LocalClipboardCapture.Failed,
                -> Unit
            }
        }
    }

    private fun enqueueAndRecordOutgoing(
        session: ClipboardSyncSession,
        snapshot: ClipboardSnapshot,
    ): SyncQueueEnqueueResult {
        val result = session.enqueueLocalSnapshot(snapshot)
        when (result) {
            is SyncQueueEnqueueResult.Accepted -> {
                val entry = result.entry
                val payload = snapshot.payload
                appendTimelineItem(
                    ClipboardSyncTimelineItem.EventItem.fromPayload(
                        id = "out-${itemSeq.incrementAndGet()}",
                        createdAtEpochMs = entry.createdAtEpochMs,
                        direction = SyncEventDirection.OUTGOING,
                        payload = payload,
                        byteSize = if (payload is ClipboardPayload.Text) entry.bodyLength else null,
                        source = snapshot.source,
                        eventId = entry.eventId,
                    ),
                )
                historyRecorder.recordOutgoing(currentDevice, payload)
            }

            is SyncQueueEnqueueResult.Rejected -> {
                appendStatusNotice(
                    kind = SyncStatusNoticeKind.OUTBOUND_REJECTED,
                    rejectionKind = result.kind,
                    detail = result.message,
                )
            }
        }
        return result
    }

    private fun canSync(session: ClipboardSyncSession): Boolean =
        !disposed.get() && !isPausedByUser && activeSession === session

    private suspend fun handleInboundEvent(event: InboundSyncEvent) {
        // Closing joins the old reader before installing its successor.
        val session = activeSession ?: return
        if (!canSync(session)) return
        val access = page.clipboardAccess
        val outcome = localAdapter.applyRemotePayload(event.payload, event.negotiatedHtmlMode) {
            access != null && access === page.clipboardAccess && canSync(session)
        }
        if (!canSync(session)) return
        if (outcome == RemoteClipboardApplyOutcome.Skipped) {
            diagnostics.record(
                level = DiagnosticLevel.DEBUG,
                stage = DiagnosticStage.CLIPBOARD,
                event = "sync.inbound.clipboard_skipped",
                sessionId = session.sessionId,
                opId = event.diagnosticOpId,
                deviceId = currentDevice.id,
                fields = mapOf(
                    "eventId" to event.eventId.toString(),
                    "reason" to if (access == null) "page_covered" else "page_changed",
                ),
            )
        }

        appendTimelineItem(
            ClipboardSyncTimelineItem.EventItem.fromPayload(
                id = "in-${event.eventId}-${itemSeq.incrementAndGet()}",
                createdAtEpochMs = event.receivedAtEpochMs,
                direction = SyncEventDirection.INCOMING,
                payload = event.payload,
                eventId = event.eventId,
                clipboardOutcome = outcome,
            ),
        )
        historyRecorder.recordIncoming(currentDevice, event, outcome)
    }

    private fun applySessionState(next: ClipboardSyncSessionState) {
        val prevStatus = lastObservedSessionStatus
        lastObservedSessionStatus = next.status

        val uiPhase = if (isPausedByUser) {
            ClipboardSyncUiPhase.PAUSED
        } else {
            when (next.status) {
                ClipboardSyncStatus.CONNECTING -> ClipboardSyncUiPhase.CONNECTING
                ClipboardSyncStatus.SUBSCRIBING -> ClipboardSyncUiPhase.SUBSCRIBING
                ClipboardSyncStatus.ACTIVE -> ClipboardSyncUiPhase.ACTIVE
                ClipboardSyncStatus.RECONNECTING -> ClipboardSyncUiPhase.RECONNECTING
                ClipboardSyncStatus.CLOSING -> ClipboardSyncUiPhase.CLOSING
                ClipboardSyncStatus.CLOSED -> ClipboardSyncUiPhase.CLOSED
            }
        }

        _uiState.update { state ->
            state.copy(
                sessionId = next.sessionId,
                phase = uiPhase,
                transportMode = next.transportMode,
                outboundAckUpTo = next.outboundAckUpTo,
                inboundAckUpTo = next.inboundAckUpTo,
                pendingOutboundCount = next.pendingOutboundCount,
                reconnectAttempt = next.reconnectAttempt,
                closeCode = next.closeCode,
                lastErrorKind = next.lastErrorKind,
                lastErrorMessage = next.lastErrorMessage,
                lastDiagnosticOpId = next.lastDiagnosticOpId ?: state.lastDiagnosticOpId,
            )
        }

        if (prevStatus != next.status && !isPausedByUser) {
            when (next.status) {
                ClipboardSyncStatus.ACTIVE -> {
                    val notice = if (next.transportMode == ConnectionMode.RELAY) {
                        SyncStatusNoticeKind.SESSION_ACTIVE_RELAY
                    } else {
                        SyncStatusNoticeKind.SESSION_ACTIVE_DIRECT
                    }
                    appendStatusNotice(notice)
                }

                ClipboardSyncStatus.RECONNECTING -> {
                    appendStatusNotice(
                        kind = SyncStatusNoticeKind.SESSION_RECONNECTING,
                        closeCode = next.closeCode,
                        errorKind = next.lastErrorKind,
                        diagnosticOpId = next.lastDiagnosticOpId,
                    )
                }

                ClipboardSyncStatus.CLOSED -> {
                    appendStatusNotice(
                        kind = SyncStatusNoticeKind.SESSION_CLOSED,
                        closeCode = next.closeCode,
                        errorKind = next.lastErrorKind,
                        detail = next.lastErrorMessage,
                        diagnosticOpId = next.lastDiagnosticOpId,
                    )
                    diagnostics.record(
                        level = DiagnosticLevel.INFO,
                        stage = DiagnosticStage.CLIPBOARD,
                        event = "sync.ui.session_closed",
                        opId = next.lastDiagnosticOpId,
                        sessionId = next.sessionId,
                        deviceId = currentDevice.id,
                        errorKind = next.lastErrorKind,
                    )
                }

                ClipboardSyncStatus.CONNECTING,
                ClipboardSyncStatus.SUBSCRIBING,
                ClipboardSyncStatus.CLOSING,
                -> Unit
            }
        }
    }

    private fun appendStatusNotice(
        kind: SyncStatusNoticeKind,
        closeCode: SyncCloseCode? = null,
        errorKind: com.doraemon.windsend.diagnostics.DiagnosticErrorKind? = null,
        rejectionKind: com.doraemon.windsend.protocol.sync.SyncQueueRejectionKind? = null,
        detail: String? = null,
        diagnosticOpId: String? = null,
    ) {
        appendTimelineItem(
            ClipboardSyncTimelineItem.StatusItem(
                id = "status-${itemSeq.incrementAndGet()}",
                createdAtEpochMs = nowEpochMs(),
                kind = kind,
                closeCode = closeCode,
                errorKind = errorKind,
                rejectionKind = rejectionKind,
                detail = detail,
                diagnosticOpId = diagnosticOpId,
            ),
        )
    }

    private fun appendTimelineItem(item: ClipboardSyncTimelineItem) {
        _uiState.update { state ->
            state.copy(
                timeline = ClipboardSyncTimelinePolicy.appendBounded(state.timeline, item),
            )
        }
    }

    private fun effectiveMaxImageBytes(): Int {
        return activeSession?.state?.value?.negotiatedCapabilities?.maxBodyBytes
            ?: SyncProtocolConstants.DEFAULT_MAX_BODY_BYTES
    }
}
