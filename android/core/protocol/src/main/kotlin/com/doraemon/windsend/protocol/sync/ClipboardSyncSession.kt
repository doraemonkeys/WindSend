package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.SystemDiagnosticClock
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong
import kotlin.random.Random

enum class ClipboardSyncStatus {
    CONNECTING,
    SUBSCRIBING,
    ACTIVE,
    RECONNECTING,
    CLOSING,
    CLOSED,
}

data class ClipboardSyncSessionState(
    val sessionId: String,
    val status: ClipboardSyncStatus = ClipboardSyncStatus.CONNECTING,
    val transportMode: ConnectionMode? = null,
    val attachEpoch: Int = 0,
    val outboundAckUpTo: Long = 0L,
    val inboundAckUpTo: Long = 0L,
    val pendingOutboundCount: Int = 0,
    val pendingOutboundBytes: Int = 0,
    val reconnectAttempt: Int = 0,
    val negotiatedCapabilities: SyncCapabilities? = null,
    val closeCode: SyncCloseCode? = null,
    val lastErrorKind: DiagnosticErrorKind? = null,
    val lastErrorMessage: String? = null,
    val lastDiagnosticOpId: String? = null,
)

data class ClipboardSyncSessionConfig(
    val reconnectBackoffMs: List<Long> = DEFAULT_RECONNECT_BACKOFF_MS,
    val reconnectJitterRatio: Double = DEFAULT_RECONNECT_JITTER_RATIO,
    val subscribeAckTimeoutMs: Long = DEFAULT_SUBSCRIBE_ACK_TIMEOUT_MS,
    val heartbeatIdleMs: Long = DEFAULT_HEARTBEAT_IDLE_MS,
    val heartbeatAckTimeoutMs: Long = DEFAULT_HEARTBEAT_ACK_TIMEOUT_MS,
    val peerSilenceTimeoutMs: Long = DEFAULT_PEER_SILENCE_TIMEOUT_MS,
    val livenessTickMs: Long = DEFAULT_LIVENESS_TICK_MS,
    val closeFlushTimeoutMs: Long = DEFAULT_CLOSE_FLUSH_TIMEOUT_MS,
) {
    companion object {
        val DEFAULT_RECONNECT_BACKOFF_MS: List<Long> = listOf(0L, 1_000L, 2_000L, 4_000L, 8_000L, 15_000L)
        const val DEFAULT_RECONNECT_JITTER_RATIO: Double = 0.2
        const val DEFAULT_SUBSCRIBE_ACK_TIMEOUT_MS: Long = 10_000L
        const val DEFAULT_HEARTBEAT_IDLE_MS: Long = 30_000L
        const val DEFAULT_HEARTBEAT_ACK_TIMEOUT_MS: Long = 10_000L
        const val DEFAULT_PEER_SILENCE_TIMEOUT_MS: Long = 60_000L
        const val DEFAULT_LIVENESS_TICK_MS: Long = 1_000L
        const val DEFAULT_CLOSE_FLUSH_TIMEOUT_MS: Long = 800L
    }
}

data class InboundSyncEvent(
    val eventId: Long,
    val payload: ClipboardPayload,
    val negotiatedHtmlMode: SyncHtmlMode,
    val receivedAtEpochMs: Long,
    val diagnosticOpId: String,
)

/**
 * Pure-JVM `subscribeClipboard` v1 session coordinator managing handshake negotiation, bounded
 * outbound replay, `start`/`resume` token rotation, reconnect backoff, and correlated
 * `sessionId`/`opId` diagnostics. Delegates steady-state frame I/O to [SyncAttachLoop].
 */
class ClipboardSyncSession(
    private val deviceId: String,
    private val scope: CoroutineScope,
    private val transportConnector: ClipboardSyncTransportConnector,
    private val onInboundEvent: suspend (InboundSyncEvent) -> Unit,
    private val localCapabilities: SyncCapabilities = SyncCapabilities.defaultV1(),
    private val queueLimits: SyncQueueLimits = SyncQueueLimits(),
    private val config: ClipboardSyncSessionConfig = ClipboardSyncSessionConfig(),
    private val diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
    private val clock: DiagnosticClock = SystemDiagnosticClock,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val nextRandomDouble: () -> Double = Random.Default::nextDouble,
    val sessionId: String = "sync-${UUID.randomUUID().toString().substring(0, 12)}",
) {
    private val queue = SyncOutboundQueue(sessionId = sessionId, limits = queueLimits)
    private val _state = MutableStateFlow(ClipboardSyncSessionState(sessionId = sessionId))
    val state: StateFlow<ClipboardSyncSessionState> = _state.asStateFlow()

    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val activeTransportRef = AtomicReference<ClipboardSyncTransport?>(null)
    private val outboundWakeup = Channel<Unit>(Channel.CONFLATED)
    private val reconnectNowWakeup = Channel<Unit>(Channel.CONFLATED)

    private var runnerJob: Job? = null
    @Volatile private var resumeToken: String? = null
    @Volatile private var negotiatedCapabilities: SyncCapabilities? = null
    private val maxInboundEventId = AtomicLong(0L)
    private val attachEpoch = AtomicLong(0L)

    private val attachLoop = SyncAttachLoop(
        sessionId = sessionId,
        deviceId = deviceId,
        queue = queue,
        maxInboundEventId = maxInboundEventId,
        outboundWakeup = outboundWakeup,
        isSessionClosed = closed::get,
        onInboundEvent = onInboundEvent,
        onInboundAckUpdated = { ackId -> _state.update { it.copy(inboundAckUpTo = ackId) } },
        onQueueChanged = ::refreshQueueState,
        config = config,
        diagnostics = diagnostics,
        clock = clock,
    )

    fun start() {
        if (!started.compareAndSet(false, true)) return
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.session.start",
            sessionId = sessionId,
            deviceId = deviceId,
            fields = mapOf(
                "htmlMode" to localCapabilities.htmlMode.wireName,
                "maxBytes" to localCapabilities.maxBodyBytes.toString(),
            ),
        )
        runnerJob = scope.launch { runSessionLoop() }
    }

    fun enqueueLocalSnapshot(snapshot: ClipboardSnapshot): SyncQueueEnqueueResult {
        if (closed.get()) {
            return SyncQueueEnqueueResult.Rejected(
                kind = SyncQueueRejectionKind.PENDING_EVENT_LIMIT_EXCEEDED,
                message = "Clipboard sync session is closed",
            )
        }
        val effectiveCaps = negotiatedCapabilities ?: localCapabilities
        val result = queue.enqueue(snapshot, effectiveCaps)
        refreshQueueState()
        when (result) {
            is SyncQueueEnqueueResult.Accepted -> {
                diagnostics.record(
                    level = DiagnosticLevel.DEBUG,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.outbound.enqueued",
                    sessionId = sessionId,
                    deviceId = deviceId,
                    fields = mapOf(
                        "eventId" to result.entry.eventId.toString(),
                        "kind" to result.entry.payloadKind.wireName,
                        "byteLen" to result.entry.bodyLength.toString(),
                        "source" to snapshot.source.name,
                    ),
                )
                outboundWakeup.trySend(Unit)
            }

            is SyncQueueEnqueueResult.Rejected -> {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.outbound.rejected",
                    sessionId = sessionId,
                    deviceId = deviceId,
                    fields = mapOf(
                        "rejection" to result.kind.name,
                        "reason" to result.message,
                    ),
                )
            }
        }
        return result
    }

    fun reconnectNow() {
        if (closed.get()) return
        reconnectNowWakeup.trySend(Unit)
    }

    suspend fun close(
        closeCode: SyncCloseCode = SyncCloseCode.USER_STOPPED,
        closeReason: String = "session closed locally",
    ) {
        if (!closed.compareAndSet(false, true)) {
            runnerJob?.join()
            return
        }
        _state.update { it.copy(status = ClipboardSyncStatus.CLOSING, closeCode = closeCode) }
        val transport = activeTransportRef.getAndSet(null)
        if (transport != null) {
            withContext(NonCancellable + ioDispatcher) {
                SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, closeCode, closeReason)
                runCatching { transport.close() }
            }
        }
        runnerJob?.cancel()
        runnerJob?.join()
        finalizeClosed(closeCode = closeCode, errorKind = null, errorMessage = null, opId = null)
    }

    private suspend fun runSessionLoop() {
        var reconnectAttempt = 0
        try {
            while (!closed.get() && scope.isActive) {
                val epoch = attachEpoch.incrementAndGet().toInt()
                val opId = diagnostics.nextOperationId()
                val outcome = withContext(DiagnosticOperationContext(opId)) {
                    runAttachAttempt(epoch = epoch, opId = opId)
                }
                if (closed.get()) break

                when (outcome) {
                    is SyncAttachOutcome.FatalClose -> {
                        finalizeClosed(
                            closeCode = outcome.closeCode,
                            errorKind = outcome.errorKind,
                            errorMessage = outcome.errorMessage,
                            opId = opId,
                        )
                        return
                    }

                    is SyncAttachOutcome.Retryable -> {
                        if (outcome.wasActive) reconnectAttempt = 0
                        val delayMs = computeBackoffMs(reconnectAttempt)
                        reconnectAttempt += 1
                        _state.update {
                            it.copy(
                                status = ClipboardSyncStatus.RECONNECTING,
                                reconnectAttempt = reconnectAttempt,
                                closeCode = outcome.closeCode,
                                lastErrorKind = outcome.errorKind,
                                lastErrorMessage = outcome.errorMessage,
                                lastDiagnosticOpId = opId,
                            )
                        }
                        diagnostics.record(
                            level = DiagnosticLevel.INFO,
                            stage = DiagnosticStage.CLIPBOARD,
                            event = "sync.reconnect.scheduled",
                            opId = opId,
                            sessionId = sessionId,
                            deviceId = deviceId,
                            errorKind = outcome.errorKind,
                            fields = mapOf(
                                "attempt" to reconnectAttempt.toString(),
                                "delayMs" to delayMs.toString(),
                                "closeCode" to (outcome.closeCode?.wireName ?: "none"),
                            ),
                        )
                        if (awaitBackoffOrReconnectNow(delayMs)) {
                            reconnectAttempt = 0
                        }
                    }
                }
            }
        } catch (err: CancellationException) {
            if (!closed.get()) throw err
        } finally {
            activeTransportRef.getAndSet(null)?.let { leftover ->
                withContext(NonCancellable + ioDispatcher) { runCatching { leftover.close() } }
            }
        }
    }

    private suspend fun runAttachAttempt(epoch: Int, opId: String): SyncAttachOutcome {
        _state.update {
            it.copy(
                status = ClipboardSyncStatus.CONNECTING,
                attachEpoch = epoch,
                transportMode = null,
                closeCode = null,
                lastErrorKind = null,
                lastErrorMessage = null,
                lastDiagnosticOpId = opId,
            )
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.attach.start",
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            fields = mapOf("epoch" to epoch.toString(), "isResume" to (resumeToken != null).toString()),
        )

        val transport = try {
            transportConnector.connect()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val errorKind = (err as? ProtocolException)?.errorKind ?: DiagnosticErrorKind.UNKNOWN
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CLIPBOARD,
                event = "sync.attach.connect_failed",
                opId = opId,
                sessionId = sessionId,
                deviceId = deviceId,
                errorKind = errorKind,
                fields = mapOf(
                    "errorType" to err::class.java.simpleName,
                    "errorMessage" to (err.message ?: "no message"),
                ),
            )
            return if (isFatalConnectFailure(err)) {
                SyncAttachOutcome.FatalClose(null, errorKind, err.message)
            } else {
                SyncAttachOutcome.Retryable(false, null, errorKind, err.message)
            }
        }

        activeTransportRef.set(transport)
        if (closed.get()) {
            activeTransportRef.compareAndSet(transport, null)
            withContext(NonCancellable + ioDispatcher) { runCatching { transport.close() } }
            return SyncAttachOutcome.FatalClose(SyncCloseCode.USER_STOPPED, null, null)
        }

        try {
            _state.update { it.copy(status = ClipboardSyncStatus.SUBSCRIBING, transportMode = transport.mode) }
            transport.writeFrame(SyncFrame.headOnly(buildSubscribeHead()))

            val ackFrame = withTimeoutOrNull(config.subscribeAckTimeoutMs) {
                transport.readFrame(maxBodyBytes = 0)
            } ?: return SyncAttachOutcome.Retryable(
                wasActive = false,
                closeCode = null,
                errorKind = DiagnosticErrorKind.TIMEOUT,
                errorMessage = "Timed out waiting for subscribeAck",
            )

            val handshakeFailure = processSubscribeHandshakeFrame(transport, ackFrame, epoch, opId)
            if (handshakeFailure != null) return handshakeFailure

            val negotiated = negotiatedCapabilities ?: localCapabilities
            return attachLoop.run(transport = transport, negotiated = negotiated, opId = opId)
        } catch (err: CancellationException) {
            throw err
        } catch (err: ProtocolException) {
            val isFraming = err is ProtocolException.Framing
            if (isFraming) {
                SyncAttachLoop.bestEffortSendClose(
                    transport,
                    config.closeFlushTimeoutMs,
                    SyncCloseCode.PROTOCOL_ERROR,
                    err.message ?: "protocol framing error",
                )
            }
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CLIPBOARD,
                event = "sync.attach.ended",
                opId = opId,
                sessionId = sessionId,
                deviceId = deviceId,
                errorKind = err.errorKind,
                fields = mapOf("errorMessage" to (err.message ?: "no message")),
            )
            return if (isFraming) {
                SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, err.errorKind, err.message)
            } else {
                SyncAttachOutcome.Retryable(
                    wasActive = _state.value.status == ClipboardSyncStatus.ACTIVE,
                    closeCode = null,
                    errorKind = err.errorKind,
                    errorMessage = err.message,
                )
            }
        } finally {
            activeTransportRef.compareAndSet(transport, null)
            withContext(NonCancellable + ioDispatcher) { runCatching { transport.close() } }
        }
    }

    private suspend fun processSubscribeHandshakeFrame(
        transport: ClipboardSyncTransport,
        frame: SyncFrame,
        epoch: Int,
        opId: String,
    ): SyncAttachOutcome? {
        return when (val head = frame.head) {
            is SyncFrameHead.SubscribeAck -> {
                if (head.version != SyncProtocolConstants.FRAME_VERSION) {
                    val reason = "expected ${SyncProtocolConstants.FRAME_VERSION}, got ${head.version}"
                    SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.UNSUPPORTED_VERSION, reason)
                    return SyncAttachOutcome.FatalClose(SyncCloseCode.UNSUPPORTED_VERSION, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
                }
                if (head.sessionId != sessionId) {
                    val reason = "subscribeAck carried unexpected sessionId"
                    SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
                    return SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
                }
                if (!head.capabilities.meetsMinimumRequirements()) {
                    val reason = "negotiated capabilities missing textBundle"
                    SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.UNSUPPORTED_CAPABILITIES, reason)
                    return SyncAttachOutcome.FatalClose(SyncCloseCode.UNSUPPORTED_CAPABILITIES, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
                }

                negotiatedCapabilities = head.capabilities
                when (val accepted = head.accepted) {
                    is SubscribeAccepted.Start -> {
                        if (!head.capabilities.coversReplayRequirements(queue.replayRequirements())) {
                            val reason = "negotiated capabilities cannot cover queued pre-handshake events"
                            SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.UNSUPPORTED_CAPABILITIES, reason)
                            return SyncAttachOutcome.FatalClose(SyncCloseCode.UNSUPPORTED_CAPABILITIES, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
                        }
                        resumeToken = accepted.resumeToken
                    }

                    is SubscribeAccepted.Resume -> {
                        resumeToken = accepted.resumeToken
                        queue.pruneAckedUpTo(accepted.resumeAckUpTo)
                    }
                }
                refreshQueueState()
                _state.update {
                    it.copy(
                        status = ClipboardSyncStatus.ACTIVE,
                        attachEpoch = epoch,
                        transportMode = transport.mode,
                        reconnectAttempt = 0,
                        negotiatedCapabilities = head.capabilities,
                        closeCode = null,
                        lastErrorKind = null,
                        lastErrorMessage = null,
                        lastDiagnosticOpId = opId,
                    )
                }
                diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.attach.active",
                    opId = opId,
                    sessionId = sessionId,
                    deviceId = deviceId,
                    fields = mapOf(
                        "epoch" to epoch.toString(),
                        "transportMode" to transport.mode.wireTag,
                        "htmlMode" to head.capabilities.htmlMode.wireName,
                        "maxBytes" to head.capabilities.maxBodyBytes.toString(),
                        "pendingReplay" to queue.pendingCount().toString(),
                    ),
                )
                null
            }

            is SyncFrameHead.Close -> SyncAttachLoop.mapRemoteCloseOutcome(
                diagnostics = diagnostics,
                sessionId = sessionId,
                deviceId = deviceId,
                head = head,
                wasActive = false,
                opId = opId,
            )

            else -> {
                val reason = "Expected subscribeAck as first response frame, got ${head.wireKind}"
                SyncAttachLoop.bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
                SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
            }
        }
    }

    private fun buildSubscribeHead(): SyncFrameHead.Subscribe {
        val token = resumeToken
        val request = if (token == null) {
            SubscribeRequest.Start(sessionId = sessionId)
        } else {
            SubscribeRequest.Resume(
                sessionId = sessionId,
                resumeToken = token,
                resumeAckUpTo = maxInboundEventId.get(),
                replayRequirements = queue.replayRequirements(),
            )
        }
        return SyncFrameHead.Subscribe(
            version = SyncProtocolConstants.FRAME_VERSION,
            request = request,
            capabilities = localCapabilities,
        )
    }

    private fun isFatalConnectFailure(err: Throwable): Boolean = when (err) {
        is ProtocolException.Unauthorized,
        is ProtocolException.TlsHandshake,
        is ProtocolException.RelayAuthFailed,
        is ProtocolException.PairingRejected,
        is ProtocolException.Crypto,
        is ProtocolException.RequestRejected,
        -> true

        else -> false
    }

    private fun computeBackoffMs(attempt: Int): Long {
        if (config.reconnectBackoffMs.isEmpty()) return 0L
        val base = config.reconnectBackoffMs[attempt.coerceIn(0, config.reconnectBackoffMs.lastIndex)]
        if (base <= 0L || config.reconnectJitterRatio <= 0.0) return base
        val jitterFactor = 1.0 + ((nextRandomDouble() * 2.0) - 1.0) * config.reconnectJitterRatio
        return (base.toDouble() * jitterFactor).roundToLong().coerceAtLeast(0L)
    }

    private suspend fun awaitBackoffOrReconnectNow(delayMs: Long): Boolean {
        if (delayMs <= 0L) {
            reconnectNowWakeup.tryReceive()
            return false
        }
        return withTimeoutOrNull(delayMs) {
            reconnectNowWakeup.receive()
            true
        } ?: false
    }

    private fun refreshQueueState() {
        _state.update {
            it.copy(
                outboundAckUpTo = queue.ackUpTo(),
                pendingOutboundCount = queue.pendingCount(),
                pendingOutboundBytes = queue.pendingBytes(),
            )
        }
    }

    private fun finalizeClosed(
        closeCode: SyncCloseCode?,
        errorKind: DiagnosticErrorKind?,
        errorMessage: String?,
        opId: String?,
    ) {
        closed.set(true)
        _state.update {
            it.copy(
                status = ClipboardSyncStatus.CLOSED,
                closeCode = closeCode ?: it.closeCode,
                lastErrorKind = errorKind,
                lastErrorMessage = errorMessage,
                lastDiagnosticOpId = opId ?: it.lastDiagnosticOpId,
            )
        }
        diagnostics.record(
            level = DiagnosticLevel.INFO,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.session.closed",
            opId = opId,
            sessionId = sessionId,
            deviceId = deviceId,
            errorKind = errorKind,
            fields = mapOf(
                "closeCode" to (closeCode?.wireName ?: "none"),
                "outboundAckUpTo" to queue.ackUpTo().toString(),
                "inboundAckUpTo" to maxInboundEventId.get().toString(),
            ),
        )
    }
}
