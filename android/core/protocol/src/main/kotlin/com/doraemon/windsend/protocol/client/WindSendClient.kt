package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.MatchResponseBody
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.SetRelayServerRequest
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import com.doraemon.windsend.protocol.relay.RelayPingResult
import com.doraemon.windsend.protocol.relay.RelayTransportConnector
import com.doraemon.windsend.protocol.sync.ClipboardSyncTransport
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.ConnectionPreference
import com.doraemon.windsend.protocol.transfer.OpenedSession
import com.doraemon.windsend.protocol.transfer.SessionConnector
import com.doraemon.windsend.protocol.transport.NetworkResult
import com.doraemon.windsend.protocol.transport.RouteHint
import com.doraemon.windsend.protocol.transport.RouteOutcome
import com.doraemon.windsend.protocol.transport.map
import com.doraemon.windsend.protocol.transport.requireSuccess
import com.doraemon.windsend.protocol.transport.verify
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.security.cert.X509Certificate
import java.time.Clock

/**
 * High-level WindSend protocol client unifying direct pinned TLS and cross-network Relay transport.
 *
 * Security boundary:
 * - Only [match] uses [TlsTrustPolicy.BootstrapPairing] to fetch initial credentials.
 * - Every authenticated direct or relayed operation requires [TlsTrustPolicy.PinnedCa].
 *
 * High-frequency LAN protection:
 * - Single-shot RPCs over Direct LAN close immediately without sending `endConnection` (zero
 *   extra RTT); relayed single-shot RPCs send `endConnection` before closing so desktop relay
 *   bridge tasks shut down cleanly.
 */
class WindSendClient(
    private val connectionFactory: TlsConnectionFactory,
    private val diagnostics: DiagnosticRecorder,
    private val relayConnector: RelayTransportConnector? = null,
    private val runtimeRegistry: DeviceRuntimeRegistry = DeviceRuntimeRegistry(),
    private val networkEnvironment: NetworkEnvironmentProvider = NetworkEnvironmentProvider.DefaultLan,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: Clock = Clock.systemUTC(),
    private val onDirectFallbackToRelay: (DeviceProfile) -> Unit = {},
) {
    val router: TransportRouter = TransportRouter(
        directConnector = connectionFactory,
        relayConnector = relayConnector,
        runtimeRegistry = runtimeRegistry,
        networkEnvironment = networkEnvironment,
        diagnostics = diagnostics,
        ioDispatcher = ioDispatcher,
        wallClock = clock,
    )

    suspend fun match(
        endpoint: DeviceEndpoint,
        localDeviceName: String,
        timeoutMs: Int = ClientTimeouts.DEFAULT_MATCH_TIMEOUT_MS,
        emitDiagnostics: Boolean = true,
        hint: RouteHint? = null,
    ): MatchOutcome {
        val trace = if (emitDiagnostics) {
            diagnostics.startOperation(
                stage = DiagnosticStage.HANDSHAKE,
                event = "rpc.match.start",
                opId = currentDiagnosticOpId(),
                fields = mapOf("endpoint" to endpoint.authority),
            )
        } else {
            null
        }

        return try {
            val connected = connectionFactory.connect(
                endpoint, TlsTrustPolicy.BootstrapPairing, timeoutMs, hint,
            ).requireSuccess()
            val connection = connected.value
            // Bootstrap TLS alone cannot verify a peer. A valid rejection is a policy decision.
            connected.verification.verify(onFailure = { err ->
                when (mapSessionIoError(err)) {
                    is ProtocolException.NetworkUnreachable, is ProtocolException.Timeout,
                    is ProtocolException.TlsHandshake, is ProtocolException.Framing -> RouteOutcome.FAILED
                    else -> RouteOutcome.INCONCLUSIVE
                }
            }) {
                trace?.milestone(
                    event = "rpc.match.tls_connected",
                    fields = mapOf("peerCertCount" to connection.peerCertificates.size.toString()),
                )

                val response = try {
                    val request = RouteRequestHead(
                        action = RouteAction.MATCH,
                        deviceName = localDeviceName,
                        timeIp = MATCH_PLACEHOLDER_TIME_IP,
                        aad = "",
                    )
                    runCancellableBlockingIo(connection, timeoutMs, ioDispatcher) {
                        WireFrameCodec.writeRequestFrame(connection.output, request)
                        WireFrameCodec.readResponseFrame(connection.input, WireFrameCodec.MAX_CONTROL_BODY_BYTES)
                    }
                } finally {
                    // SSLSocket.close() writes TLS close_notify; keep it strictly off the caller's
                    // dispatcher (e.g. Android Main) to prevent NetworkOnMainThreadException.
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { connection.close() }
                    }
                }

                if (response.head.isUnauthorized) {
                    throw ProtocolException.PairingRejected(
                        statusCode = response.head.code,
                        message = response.head.msg.ifBlank { "Pairing is not enabled on remote device" },
                    )
                }
                if (!response.head.isSuccess) {
                    throw ProtocolException.PairingRejected(
                        statusCode = response.head.code,
                        message = response.head.msg.ifBlank { "Pairing rejected with code ${response.head.code}" },
                    )
                }

                val body = parseAndValidateMatchBody(
                    rawMsg = response.head.msg,
                    peerCerts = connection.peerCertificates,
                    endpoint = endpoint,
                )
                trace?.complete(
                    event = "rpc.match.complete",
                    fields = mapOf("remoteDevice" to body.deviceName),
                )
                body
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val protocolErr = mapSessionIoError(err)
            trace?.fail(
                errorKind = protocolErr.errorKind,
                event = "rpc.match.failed",
                throwable = protocolErr,
                fields = mapOf("endpoint" to endpoint.authority),
            )
            throw protocolErr
        }
    }

    suspend fun openSession(
        endpoint: DeviceEndpoint,
        secretKeyHex: String,
        tlsPolicy: TlsTrustPolicy.PinnedCa,
        localDeviceName: String,
        connectTimeoutMs: Int = ClientTimeouts.DEFAULT_CONNECT_TIMEOUT_MS,
    ): WindSendSession {
        return router.openDirectSession(
            endpoint = endpoint,
            secretKeyHex = secretKeyHex,
            tlsPolicy = tlsPolicy,
            localDeviceName = localDeviceName,
            connectTimeoutMs = connectTimeoutMs,
        ).getOrThrow()
    }

    /**
     * Builds a network-aware [SessionConnector] for pooled multi-worker uploads and downloads.
     */
    fun sessionConnector(
        profile: DeviceProfile,
        localDeviceName: String,
        preferDirectFirst: Boolean = false,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ): SessionConnector = router.sessionConnector(
        profile = profile,
        localDeviceName = localDeviceName,
        preferDirectFirst = preferDirectFirst,
        timeouts = timeouts,
        onDirectFallbackToRelay = onDirectFallbackToRelay,
    )

    suspend fun pingRelay(
        relayEndpoint: DeviceEndpoint,
        relaySecretKey: String?,
        cachedKdf: RelayKdfCache? = null,
        timeoutMs: Int = ClientTimeouts.DEFAULT_RELAY_CONNECT_TIMEOUT_MS,
    ): RelayPingResult {
        val connector = relayConnector
            ?: throw ProtocolException.RelayDeviceOffline("Relay transport is not configured")
        return connector.pingRelay(
            relayEndpoint = relayEndpoint,
            relaySecretKey = relaySecretKey,
            cachedKdf = cachedKdf,
            timeoutMs = timeoutMs,
        )
    }

    /** Discovery and prewarm must never contact a relay or mark the device unreachable. */
    suspend fun probeDirect(
        profile: DeviceProfile,
        localDeviceName: String,
        endpoint: DeviceEndpoint,
        timeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
        hint: RouteHint? = null,
    ): NetworkResult<Unit> = router.openDirectSession(
        endpoint, profile.secretKeyHex, profile.tlsPolicy, localDeviceName, timeoutMs, hint,
    ).map { session ->
        try {
            session.ping(readTimeoutMs = timeoutMs)
        } finally {
            withContext(NonCancellable + ioDispatcher) { runCatching { session.close() } }
        }
    }

    suspend fun ping(
        profile: DeviceProfile,
        localDeviceName: String,
        timeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
        emitDiagnostics: Boolean = true,
    ) {
        val timeouts = ClientTimeouts(
            connectMs = timeoutMs,
            relayConnectMs = maxOf(timeoutMs, ClientTimeouts.DEFAULT_RELAY_CONNECT_TIMEOUT_MS),
            readMs = timeoutMs,
            probeMs = timeoutMs,
        )
        runTracedSession(
            actionName = "ping",
            profile = profile,
            localDeviceName = localDeviceName,
            timeouts = timeouts,
            emitDiagnostics = emitDiagnostics,
        ) { opened, _ ->
            // Keep direct LAN pings fast (1.5s default), while giving two-hop cross-network
            // relay pings the standard RPC read timeout so high-latency mobile links don't flake.
            val pingReadTimeoutMs = if (opened.mode == ConnectionMode.RELAY) {
                maxOf(timeoutMs, ClientTimeouts.DEFAULT_READ_TIMEOUT_MS)
            } else {
                timeoutMs
            }
            opened.session.ping(readTimeoutMs = pingReadTimeoutMs)
        }
    }

    suspend fun copy(
        profile: DeviceProfile,
        localDeviceName: String,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ): CopyPayload {
        return runTracedSession(
            actionName = "copy",
            profile = profile,
            localDeviceName = localDeviceName,
            timeouts = timeouts,
            emitDiagnostics = true,
        ) { opened, trace ->
            val payload = opened.session.copy(readTimeoutMs = timeouts.clipboardReadMs)
            trace?.milestone(
                event = "rpc.copy.received",
                level = DiagnosticLevel.DEBUG,
                fields = when (payload) {
                    is CopyPayload.Text -> mapOf(
                        "dataType" to "text",
                        "charLength" to payload.text.length.toString(),
                    )

                    is CopyPayload.Image -> mapOf(
                        "dataType" to "clip-image",
                        "byteLength" to payload.pngBytes.size.toString(),
                    )

                    is CopyPayload.Files -> buildMap {
                        put("dataType", "files")
                        put("fileCount", payload.plan.totalFiles.toString())
                        put("directoryCount", payload.plan.directories.size.toString())
                        put("totalBytes", payload.plan.totalBytes.toString())
                        payload.reportedTotalBytes?.let { put("reportedTotalBytes", it.toString()) }
                    }
                },
            )
            payload
        }
    }

    suspend fun pasteText(
        profile: DeviceProfile,
        text: String,
        localDeviceName: String,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ) {
        runTracedSession(
            actionName = "pasteText",
            profile = profile,
            localDeviceName = localDeviceName,
            timeouts = timeouts,
            emitDiagnostics = true,
            extraStartFields = mapOf("charLength" to text.length.toString()),
        ) { opened, _ ->
            opened.session.pasteText(text = text, readTimeoutMs = timeouts.readMs)
        }
    }

    suspend fun syncClipboard(
        profile: DeviceProfile,
        input: SyncClipboardInput,
        localDeviceName: String,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ): SyncClipboardPayload {
        val inputFields = when (input) {
            is SyncClipboardInput.Text -> mapOf(
                "sendType" to "text",
                "sendChars" to input.text.length.toString(),
            )

            is SyncClipboardInput.Image -> mapOf(
                "sendType" to "clip-image",
                "sendBytes" to input.imageBytes.size.toString(),
            )
        }
        return runTracedSession(
            actionName = "syncClipboard",
            profile = profile,
            localDeviceName = localDeviceName,
            timeouts = timeouts,
            emitDiagnostics = true,
            extraStartFields = inputFields,
        ) { opened, trace ->
            val result = opened.session.syncClipboard(input = input, readTimeoutMs = timeouts.clipboardReadMs)
            trace?.milestone(
                event = "rpc.syncClipboard.received",
                level = DiagnosticLevel.DEBUG,
                fields = when (result) {
                    is SyncClipboardPayload.Text -> mapOf(
                        "recvType" to "text",
                        "recvChars" to result.text.length.toString(),
                    )

                    is SyncClipboardPayload.Image -> mapOf(
                        "recvType" to "clip-image",
                        "recvBytes" to result.pngBytes.size.toString(),
                    )
                },
            )
            result
        }
    }

    suspend fun setRelayServer(
        profile: DeviceProfile,
        request: SetRelayServerRequest,
        localDeviceName: String,
        preference: ConnectionPreference = ConnectionPreference.AUTO,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ) {
        runTracedSession(
            actionName = "setRelayServer",
            profile = profile,
            localDeviceName = localDeviceName,
            timeouts = timeouts,
            preference = preference,
            emitDiagnostics = true,
            extraStartFields = mapOf(
                "enableRelay" to request.enableRelay.toString(),
                "hasRelayAddress" to request.relayServerAddress.isNotBlank().toString(),
            ),
        ) { opened, _ ->
            opened.session.setRelayServer(request = request, readTimeoutMs = timeouts.readMs)
        }
    }

    /**
     * Opens a pinned TLS or relayed session via the LAN-first [TransportRouter] and upgrades it
     * to a full-duplex `subscribeClipboard` [ClipboardSyncTransport].
     */
    suspend fun openClipboardSyncTransport(
        profile: DeviceProfile,
        localDeviceName: String,
        preference: ConnectionPreference = ConnectionPreference.AUTO,
        timeouts: ClientTimeouts = ClientTimeouts(),
    ): ClipboardSyncTransport {
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.PROTOCOL,
            event = "rpc.subscribeClipboard.start",
            opId = currentDiagnosticOpId(),
            deviceId = profile.id,
            fields = mapOf("endpoint" to profile.displayAuthority),
        )
        return withContext(DiagnosticOperationContext(trace.opId)) {
            var opened: OpenedSession? = null
            var upgraded = false
            try {
                val session = router.openSession(
                    profile = profile,
                    localDeviceName = localDeviceName,
                    preference = preference,
                    timeouts = timeouts,
                    onDirectFallbackToRelay = onDirectFallbackToRelay,
                )
                opened = session
                trace.milestone(
                    event = "rpc.subscribeClipboard.connected",
                    fields = mapOf(
                        "mode" to session.mode.wireTag,
                        "sni" to (session.session.sniHost ?: "none"),
                    ),
                )
                val transport = session.session.upgradeToClipboardSync(
                    mode = session.mode,
                    readTimeoutMs = timeouts.readMs,
                )
                upgraded = true
                trace.complete(
                    event = "rpc.subscribeClipboard.upgraded",
                    fields = mapOf("mode" to session.mode.wireTag),
                )
                transport
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                val protocolErr = mapSessionIoError(err)
                trace.fail(
                    errorKind = protocolErr.errorKind,
                    event = "rpc.subscribeClipboard.failed",
                    throwable = protocolErr,
                    fields = mapOf("endpoint" to profile.displayAuthority),
                )
                throw protocolErr
            } finally {
                if (!upgraded && opened != null) {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { opened.session.close() }
                    }
                }
            }
        }
    }

    private suspend fun <T> runTracedSession(
        actionName: String,
        profile: DeviceProfile,
        localDeviceName: String,
        timeouts: ClientTimeouts,
        preference: ConnectionPreference = ConnectionPreference.AUTO,
        emitDiagnostics: Boolean,
        extraStartFields: Map<String, String> = emptyMap(),
        block: suspend (OpenedSession, OperationTrace?) -> T,
    ): T {
        val startFields = LinkedHashMap<String, String>(extraStartFields.size + 1).apply {
            put("endpoint", profile.displayAuthority)
            putAll(extraStartFields)
        }
        val trace = if (emitDiagnostics) {
            diagnostics.startOperation(
                stage = DiagnosticStage.PROTOCOL,
                event = "rpc.$actionName.start",
                opId = currentDiagnosticOpId(),
                deviceId = profile.id,
                fields = startFields,
            )
        } else {
            null
        }

        val runBlock: suspend () -> T = {
            try {
                val opened: OpenedSession = router.openSession(
                    profile = profile,
                    localDeviceName = localDeviceName,
                    preference = preference,
                    timeouts = timeouts,
                    onDirectFallbackToRelay = onDirectFallbackToRelay,
                )
                trace?.milestone(
                    event = "rpc.$actionName.connected",
                    fields = mapOf(
                        "mode" to opened.mode.wireTag,
                        "sni" to (opened.session.sniHost ?: "none"),
                    ),
                )
                try {
                    val result = block(opened, trace)
                    if (opened.mode == ConnectionMode.RELAY && !opened.session.isClosed) {
                        runCatching { opened.session.endConnection(writeTimeoutMs = timeouts.probeMs) }
                    }
                    trace?.complete(
                        event = "rpc.$actionName.complete",
                        fields = mapOf("mode" to opened.mode.wireTag),
                    )
                    result
                } finally {
                    withContext(NonCancellable + ioDispatcher) {
                        runCatching { opened.session.close() }
                    }
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Throwable) {
                val protocolErr = mapSessionIoError(err)
                trace?.fail(
                    errorKind = protocolErr.errorKind,
                    event = "rpc.$actionName.failed",
                    throwable = protocolErr,
                    fields = mapOf("endpoint" to profile.displayAuthority),
                )
                throw protocolErr
            }
        }
        return if (trace != null) {
            withContext(DiagnosticOperationContext(trace.opId)) { runBlock() }
        } else {
            runBlock()
        }
    }

    private fun parseAndValidateMatchBody(
        rawMsg: String,
        peerCerts: List<X509Certificate>,
        endpoint: DeviceEndpoint,
    ): MatchOutcome {
        if (rawMsg.isBlank()) {
            throw ProtocolException.Framing("Pairing response message is empty")
        }
        val parsed = runCatching {
            WireFrameCodec.wireJson.decodeFromString<MatchResponseBody>(rawMsg)
        }.getOrElse { err ->
            throw ProtocolException.Framing("Malformed pairing response JSON", err)
        }
        val deviceName = parsed.deviceName.trim()
        val secretKeyHex = parsed.secretKeyHex.trim()
        val caPem = parsed.caCertificate.trim()
        if (deviceName.isEmpty() || secretKeyHex.isEmpty() || caPem.isEmpty()) {
            throw ProtocolException.Framing("Pairing credentials are incomplete")
        }
        // Fail fast if returned secret key is not valid AES-128/192/256 hex or CA PEM is corrupt.
        AesGcmCipher.fromHex(secretKeyHex)
        val parsedCas = CertificateInspector.parsePemCertificates(caPem)
        if (peerCerts.isNotEmpty() && !CertificateInspector.verifyPeerSignedByCa(peerCerts, parsedCas)) {
            throw ProtocolException.TlsHandshake(
                "Returned CA certificate does not verify the pairing peer certificate",
            )
        }
        return MatchOutcome(
            deviceName = deviceName,
            secretKeyHex = secretKeyHex,
            caCertificatePem = caPem,
            endpoint = endpoint,
        )
    }

    companion object {
        private const val MATCH_PLACEHOLDER_TIME_IP: String = "no need"
    }
}
