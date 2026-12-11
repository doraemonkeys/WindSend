package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.diagnostics.DiagnosticClock
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.ProtocolException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal sealed interface SyncAttachOutcome {
    data class FatalClose(
        val closeCode: SyncCloseCode?,
        val errorKind: DiagnosticErrorKind?,
        val errorMessage: String?,
    ) : SyncAttachOutcome

    data class Retryable(
        val wasActive: Boolean,
        val closeCode: SyncCloseCode?,
        val errorKind: DiagnosticErrorKind?,
        val errorMessage: String?,
    ) : SyncAttachOutcome
}

/**
 * Runs the full-duplex steady-state loop for one active `subscribeClipboard` attach generation:
 * ordered inbound frame dispatch, prioritized outbound writer pump (ACK > HeartbeatAck > Event >
 * Heartbeat), and chunk-level peer silence + heartbeat ACK liveness watchdogs.
 */
internal class SyncAttachLoop(
    private val sessionId: String,
    private val deviceId: String,
    private val queue: SyncOutboundQueue,
    private val maxInboundEventId: AtomicLong,
    private val outboundWakeup: Channel<Unit>,
    private val isSessionClosed: () -> Boolean,
    private val onInboundEvent: suspend (InboundSyncEvent) -> Unit,
    private val onInboundAckUpdated: (Long) -> Unit,
    private val onQueueChanged: () -> Unit,
    private val config: ClipboardSyncSessionConfig,
    private val diagnostics: DiagnosticRecorder,
    private val clock: DiagnosticClock,
) {
    suspend fun run(
        transport: ClipboardSyncTransport,
        negotiated: SyncCapabilities,
        opId: String,
    ): SyncAttachOutcome {
        val nowNanos = clock.monotonicNanos()
        val lastPeerProgressNanos = AtomicLong(nowNanos)
        val lastNonHeartbeatNanos = AtomicLong(nowNanos)
        val lastProbeCompletedNanos = AtomicLong(nowNanos)
        val outstandingProbeStartedNanos = AtomicLong(NO_OUTSTANDING_PROBE)
        val pendingHeartbeatAck = AtomicBoolean(false)
        val pendingHeartbeatSend = AtomicBoolean(false)
        // SubscribeRequest.Resume already communicates maxInboundEventId to the peer, so initialize
        // lastAckSentUpTo to avoid sending a redundant Ack frame immediately after resume.
        val lastAckSentUpTo = AtomicLong(maxInboundEventId.get())
        val lastSentEventId = AtomicLong(queue.ackUpTo())
        val outcomeRef = AtomicReference<SyncAttachOutcome?>(null)

        fun finishAttach(outcome: SyncAttachOutcome) {
            if (outcomeRef.compareAndSet(null, outcome)) {
                runCatching { transport.close() }
            }
        }

        // Trigger immediate replay of any queued entries accumulated prior to or during reconnect.
        outboundWakeup.trySend(Unit)

        coroutineScope {
            val writerJob = launch {
                runWriterLoop(
                    transport = transport,
                    opId = opId,
                    lastAckSentUpTo = lastAckSentUpTo,
                    lastSentEventId = lastSentEventId,
                    lastNonHeartbeatNanos = lastNonHeartbeatNanos,
                    outstandingProbeStartedNanos = outstandingProbeStartedNanos,
                    pendingHeartbeatAck = pendingHeartbeatAck,
                    pendingHeartbeatSend = pendingHeartbeatSend,
                    hasOutcome = { outcomeRef.get() != null },
                    finishAttach = ::finishAttach,
                )
            }

            val livenessJob = launch {
                runLivenessWatchdog(
                    opId = opId,
                    lastPeerProgressNanos = lastPeerProgressNanos,
                    lastNonHeartbeatNanos = lastNonHeartbeatNanos,
                    lastProbeCompletedNanos = lastProbeCompletedNanos,
                    outstandingProbeStartedNanos = outstandingProbeStartedNanos,
                    pendingHeartbeatSend = pendingHeartbeatSend,
                    hasOutcome = { outcomeRef.get() != null },
                    finishAttach = ::finishAttach,
                )
            }

            try {
                runReaderLoop(
                    transport = transport,
                    negotiated = negotiated,
                    opId = opId,
                    lastPeerProgressNanos = lastPeerProgressNanos,
                    lastNonHeartbeatNanos = lastNonHeartbeatNanos,
                    lastProbeCompletedNanos = lastProbeCompletedNanos,
                    outstandingProbeStartedNanos = outstandingProbeStartedNanos,
                    pendingHeartbeatAck = pendingHeartbeatAck,
                    lastAckSentUpTo = lastAckSentUpTo,
                    hasOutcome = { outcomeRef.get() != null },
                    finishAttach = ::finishAttach,
                )
            } finally {
                writerJob.cancel()
                livenessJob.cancel()
            }
        }

        return outcomeRef.get() ?: SyncAttachOutcome.Retryable(
            wasActive = true,
            closeCode = null,
            errorKind = DiagnosticErrorKind.NETWORK_UNREACHABLE,
            errorMessage = "Transport ended",
        )
    }

    private suspend fun runWriterLoop(
        transport: ClipboardSyncTransport,
        opId: String,
        lastAckSentUpTo: AtomicLong,
        lastSentEventId: AtomicLong,
        lastNonHeartbeatNanos: AtomicLong,
        outstandingProbeStartedNanos: AtomicLong,
        pendingHeartbeatAck: AtomicBoolean,
        pendingHeartbeatSend: AtomicBoolean,
        hasOutcome: () -> Boolean,
        finishAttach: (SyncAttachOutcome) -> Unit,
    ) {
        try {
            while (!hasOutcome() && !isSessionClosed()) {
                var sentAnything = false
                val targetAck = maxInboundEventId.get()
                if (targetAck > lastAckSentUpTo.get()) {
                    transport.writeFrame(SyncFrame.headOnly(SyncFrameHead.Ack(targetAck)))
                    lastAckSentUpTo.set(targetAck)
                    lastNonHeartbeatNanos.set(clock.monotonicNanos())
                    sentAnything = true
                } else if (pendingHeartbeatAck.compareAndSet(true, false)) {
                    transport.writeFrame(SyncFrame.headOnly(SyncFrameHead.HeartbeatAck))
                    sentAnything = true
                } else {
                    val nextOutbound = queue.pendingEntriesAfter(lastSentEventId.get()).firstOrNull()
                    if (nextOutbound != null) {
                        transport.writeFrame(nextOutbound.toEventFrame())
                        lastSentEventId.set(nextOutbound.eventId)
                        lastNonHeartbeatNanos.set(clock.monotonicNanos())
                        diagnostics.record(
                            level = DiagnosticLevel.DEBUG,
                            stage = DiagnosticStage.CLIPBOARD,
                            event = "sync.event.sent",
                            opId = opId,
                            sessionId = sessionId,
                            deviceId = deviceId,
                            fields = mapOf(
                                "eventId" to nextOutbound.eventId.toString(),
                                "kind" to nextOutbound.payloadKind.wireName,
                                "byteLen" to nextOutbound.bodyLength.toString(),
                            ),
                        )
                        sentAnything = true
                    } else if (pendingHeartbeatSend.compareAndSet(true, false)) {
                        transport.writeFrame(SyncFrame.headOnly(SyncFrameHead.Heartbeat))
                        outstandingProbeStartedNanos.set(clock.monotonicNanos())
                        sentAnything = true
                    }
                }
                if (!sentAnything) {
                    outboundWakeup.receive()
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val kind = (err as? ProtocolException)?.errorKind ?: DiagnosticErrorKind.NETWORK_UNREACHABLE
            finishAttach(
                SyncAttachOutcome.Retryable(
                    wasActive = true,
                    closeCode = null,
                    errorKind = kind,
                    errorMessage = err.message,
                ),
            )
        }
    }

    private suspend fun runLivenessWatchdog(
        opId: String,
        lastPeerProgressNanos: AtomicLong,
        lastNonHeartbeatNanos: AtomicLong,
        lastProbeCompletedNanos: AtomicLong,
        outstandingProbeStartedNanos: AtomicLong,
        pendingHeartbeatSend: AtomicBoolean,
        hasOutcome: () -> Boolean,
        finishAttach: (SyncAttachOutcome) -> Unit,
    ) {
        val silenceNanos = TimeUnit.MILLISECONDS.toNanos(config.peerSilenceTimeoutMs)
        val idleNanos = TimeUnit.MILLISECONDS.toNanos(config.heartbeatIdleMs)
        val probeTimeoutNanos = TimeUnit.MILLISECONDS.toNanos(config.heartbeatAckTimeoutMs)
        while (!hasOutcome() && !isSessionClosed()) {
            delay(config.livenessTickMs)
            val now = clock.monotonicNanos()
            if (now - lastPeerProgressNanos.get() >= silenceNanos) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.liveness.peer_silence_timeout",
                    opId = opId,
                    sessionId = sessionId,
                    deviceId = deviceId,
                )
                finishAttach(
                    SyncAttachOutcome.Retryable(
                        wasActive = true,
                        closeCode = null,
                        errorKind = DiagnosticErrorKind.TIMEOUT,
                        errorMessage = "Peer silence timeout exceeded",
                    ),
                )
                return
            }
            val probeStarted = outstandingProbeStartedNanos.get()
            if (probeStarted != NO_OUTSTANDING_PROBE && now - probeStarted >= probeTimeoutNanos) {
                diagnostics.record(
                    level = DiagnosticLevel.WARN,
                    stage = DiagnosticStage.CLIPBOARD,
                    event = "sync.liveness.heartbeat_ack_timeout",
                    opId = opId,
                    sessionId = sessionId,
                    deviceId = deviceId,
                )
                finishAttach(
                    SyncAttachOutcome.Retryable(
                        wasActive = true,
                        closeCode = null,
                        errorKind = DiagnosticErrorKind.TIMEOUT,
                        errorMessage = "Heartbeat ACK timeout exceeded",
                    ),
                )
                return
            }
            if (probeStarted == NO_OUTSTANDING_PROBE &&
                now - lastNonHeartbeatNanos.get() >= idleNanos &&
                now - lastProbeCompletedNanos.get() >= idleNanos
            ) {
                if (pendingHeartbeatSend.compareAndSet(false, true)) {
                    outboundWakeup.trySend(Unit)
                }
            }
        }
    }

    private suspend fun runReaderLoop(
        transport: ClipboardSyncTransport,
        negotiated: SyncCapabilities,
        opId: String,
        lastPeerProgressNanos: AtomicLong,
        lastNonHeartbeatNanos: AtomicLong,
        lastProbeCompletedNanos: AtomicLong,
        outstandingProbeStartedNanos: AtomicLong,
        pendingHeartbeatAck: AtomicBoolean,
        lastAckSentUpTo: AtomicLong,
        hasOutcome: () -> Boolean,
        finishAttach: (SyncAttachOutcome) -> Unit,
    ) {
        while (!hasOutcome() && !isSessionClosed()) {
            val frame = transport.readFrame(
                maxBodyBytes = negotiated.maxBodyBytes,
                onReadProgress = { lastPeerProgressNanos.set(clock.monotonicNanos()) },
            )
            if (frame == null) {
                finishAttach(
                    SyncAttachOutcome.Retryable(
                        wasActive = true,
                        closeCode = null,
                        errorKind = DiagnosticErrorKind.NETWORK_UNREACHABLE,
                        errorMessage = "Peer closed transport",
                    ),
                )
                return
            }
            lastPeerProgressNanos.set(clock.monotonicNanos())
            when (val head = frame.head) {
                is SyncFrameHead.Event -> {
                    lastNonHeartbeatNanos.set(clock.monotonicNanos())
                    val protocolFailure = handleInboundEventFrame(
                        transport = transport,
                        head = head,
                        body = frame.body,
                        negotiated = negotiated,
                        lastAckSentUpTo = lastAckSentUpTo,
                    )
                    if (protocolFailure != null) {
                        finishAttach(protocolFailure)
                        return
                    }
                }

                is SyncFrameHead.Ack -> {
                    lastNonHeartbeatNanos.set(clock.monotonicNanos())
                    queue.pruneAckedUpTo(head.ackUpTo)
                    onQueueChanged()
                    diagnostics.record(
                        level = DiagnosticLevel.DEBUG,
                        stage = DiagnosticStage.CLIPBOARD,
                        event = "sync.ack.received",
                        opId = opId,
                        sessionId = sessionId,
                        deviceId = deviceId,
                        fields = mapOf("ackUpTo" to head.ackUpTo.toString()),
                    )
                }

                SyncFrameHead.Heartbeat -> {
                    pendingHeartbeatAck.set(true)
                    outboundWakeup.trySend(Unit)
                }

                SyncFrameHead.HeartbeatAck -> {
                    if (outstandingProbeStartedNanos.getAndSet(NO_OUTSTANDING_PROBE) != NO_OUTSTANDING_PROBE) {
                        lastProbeCompletedNanos.set(clock.monotonicNanos())
                    }
                }

                is SyncFrameHead.Close -> {
                    lastNonHeartbeatNanos.set(clock.monotonicNanos())
                    finishAttach(mapRemoteCloseOutcome(diagnostics, sessionId, deviceId, head, wasActive = true, opId = opId))
                    return
                }

                is SyncFrameHead.Subscribe, is SyncFrameHead.SubscribeAck -> {
                    val reason = "Unexpected steady-state frame ${head.wireKind}"
                    bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
                    finishAttach(
                        SyncAttachOutcome.FatalClose(
                            SyncCloseCode.PROTOCOL_ERROR,
                            DiagnosticErrorKind.PROTOCOL_FRAMING,
                            reason,
                        ),
                    )
                    return
                }
            }
        }
    }

    private suspend fun handleInboundEventFrame(
        transport: ClipboardSyncTransport,
        head: SyncFrameHead.Event,
        body: ByteArray,
        negotiated: SyncCapabilities,
        lastAckSentUpTo: AtomicLong,
    ): SyncAttachOutcome.FatalClose? {
        if (!negotiated.supportsPayloadKind(head.payloadKind)) {
            val reason = "Inbound event kind ${head.payloadKind.wireName} outside negotiated capabilities"
            bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
            return SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
        }
        if (body.size > negotiated.maxBodyBytes) {
            val reason = "Inbound event body ${body.size} exceeds maxBodyBytes ${negotiated.maxBodyBytes}"
            bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
            return SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
        }
        val currentMax = maxInboundEventId.get()
        if (head.eventId <= currentMax) {
            // Duplicate retransmission: re-acknowledge up to currentMax without re-applying.
            lastAckSentUpTo.set(minOf(lastAckSentUpTo.get(), currentMax - 1L))
            outboundWakeup.trySend(Unit)
            return null
        }
        if (head.eventId != currentMax + 1L) {
            val reason = "Expected inbound eventId ${currentMax + 1L}, got ${head.eventId}"
            bestEffortSendClose(transport, config.closeFlushTimeoutMs, SyncCloseCode.PROTOCOL_ERROR, reason)
            return SyncAttachOutcome.FatalClose(SyncCloseCode.PROTOCOL_ERROR, DiagnosticErrorKind.PROTOCOL_FRAMING, reason)
        }

        val payload = ClipboardPayloadCodec.decodeBody(head.payloadKind, body)
        val eventOpId = diagnostics.nextOperationId()
        diagnostics.record(
            level = DiagnosticLevel.DEBUG,
            stage = DiagnosticStage.CLIPBOARD,
            event = "sync.event.received",
            opId = eventOpId,
            sessionId = sessionId,
            deviceId = deviceId,
            fields = mapOf(
                "eventId" to head.eventId.toString(),
                "kind" to head.payloadKind.wireName,
                "byteLen" to body.size.toString(),
            ),
        )
        maxInboundEventId.set(head.eventId)
        onInboundAckUpdated(head.eventId)
        try {
            onInboundEvent(
                InboundSyncEvent(
                    eventId = head.eventId,
                    payload = payload,
                    negotiatedHtmlMode = negotiated.htmlMode,
                    receivedAtEpochMs = clock.epochMillis(),
                    diagnosticOpId = eventOpId,
                ),
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CLIPBOARD,
                event = "sync.event.apply_failed",
                opId = eventOpId,
                sessionId = sessionId,
                deviceId = deviceId,
                fields = mapOf(
                    "eventId" to head.eventId.toString(),
                    "errorType" to err::class.java.simpleName,
                    "errorMessage" to (err.message ?: "no message"),
                ),
            )
        }
        outboundWakeup.trySend(Unit)
        return null
    }

    companion object {
        private const val NO_OUTSTANDING_PROBE: Long = Long.MIN_VALUE

        internal suspend fun bestEffortSendClose(
            transport: ClipboardSyncTransport,
            timeoutMs: Long,
            code: SyncCloseCode,
            reason: String,
        ) {
            withTimeoutOrNull(timeoutMs) {
                runCatching {
                    transport.writeFrame(SyncFrame.headOnly(SyncFrameHead.Close(code, reason)))
                }
            }
        }

        internal fun mapRemoteCloseOutcome(
            diagnostics: DiagnosticRecorder,
            sessionId: String,
            deviceId: String,
            head: SyncFrameHead.Close,
            wasActive: Boolean,
            opId: String,
        ): SyncAttachOutcome {
            diagnostics.record(
                level = DiagnosticLevel.INFO,
                stage = DiagnosticStage.CLIPBOARD,
                event = "sync.remote_close",
                opId = opId,
                sessionId = sessionId,
                deviceId = deviceId,
                fields = mapOf(
                    "closeCode" to head.closeCode.wireName,
                    "reason" to (head.closeReason ?: "none"),
                ),
            )
            val errorKind = if (head.closeCode == SyncCloseCode.PROTOCOL_ERROR ||
                head.closeCode == SyncCloseCode.UNSUPPORTED_VERSION ||
                head.closeCode == SyncCloseCode.UNSUPPORTED_CAPABILITIES
            ) {
                DiagnosticErrorKind.PROTOCOL_FRAMING
            } else {
                null
            }
            return if (head.closeCode.preventsAutomaticResume) {
                SyncAttachOutcome.FatalClose(
                    closeCode = head.closeCode,
                    errorKind = errorKind,
                    errorMessage = head.closeReason,
                )
            } else {
                SyncAttachOutcome.Retryable(
                    wasActive = wasActive,
                    closeCode = head.closeCode,
                    errorKind = errorKind,
                    errorMessage = head.closeReason,
                )
            }
        }
    }
}
