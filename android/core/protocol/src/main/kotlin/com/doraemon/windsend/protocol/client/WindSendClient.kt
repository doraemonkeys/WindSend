package com.doraemon.windsend.protocol.client

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.OperationTrace
import com.doraemon.windsend.protocol.MatchResponseBody
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.RouteAction
import com.doraemon.windsend.protocol.RouteRequestHead
import com.doraemon.windsend.protocol.WireFrameCodec
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.AuthHeaderGenerator
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.CertificateInspector
import com.doraemon.windsend.protocol.tls.TlsConnectionFactory
import com.doraemon.windsend.protocol.tls.TlsTrustPolicy
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.ConnectionPreference
import com.doraemon.windsend.protocol.transfer.OpenedSession
import com.doraemon.windsend.protocol.transfer.SessionConnector
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import java.security.cert.X509Certificate
import java.time.Clock

/**
 * High-level direct-TLS WindSend protocol client.
 *
 * Security boundary:
 * - Only [match] uses [TlsTrustPolicy.BootstrapPairing] to fetch initial credentials.
 * - Every authenticated operation requires [TlsTrustPolicy.PinnedCa] by construction.
 *
 * Observability:
 * - User-facing RPCs emit structured [DiagnosticRecorder] operation traces (connect latency, SNI,
 *   failure stage) while LAN scan probes pass `emitDiagnostics = false` so 254-host scans never
 *   flood the bounded diagnostic ring buffer.
 */
class WindSendClient(
    private val connectionFactory: TlsConnectionFactory,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clock: Clock = Clock.systemUTC(),
) {
    /**
     * Executes the one-shot `match` Quick Pair handshake against [endpoint].
     *
     * Note `windSend-rs` embeds the JSON [MatchResponseBody] inside `RouteResponseHead.msg` with
     * `dataLen = 0` and responds with HTTP 401 when "Allow to be searched" is turned off.
     */
    suspend fun match(
        endpoint: DeviceEndpoint,
        localDeviceName: String,
        timeoutMs: Int = ClientTimeouts.DEFAULT_MATCH_TIMEOUT_MS,
        emitDiagnostics: Boolean = true,
    ): MatchOutcome {
        val trace = if (emitDiagnostics) {
            diagnostics.startOperation(
                stage = DiagnosticStage.HANDSHAKE,
                event = "rpc.match.start",
                fields = mapOf("endpoint" to endpoint.authority),
            )
        } else {
            null
        }

        return try {
            val connection = connectionFactory.connect(
                endpoint = endpoint,
                trustPolicy = TlsTrustPolicy.BootstrapPairing,
                connectTimeoutMs = timeoutMs,
            )
            trace?.milestone(
                event = "rpc.match.tls_connected",
                fields = mapOf("peerCertCount" to connection.peerCertificates.size.toString()),
            )

            val response = connection.use { conn ->
                val request = RouteRequestHead(
                    action = RouteAction.MATCH,
                    deviceName = localDeviceName,
                    timeIp = MATCH_PLACEHOLDER_TIME_IP,
                    aad = "",
                )
                runCancellableBlockingIo(conn, timeoutMs, ioDispatcher) {
                    WireFrameCodec.writeRequestFrame(conn.output, request)
                    WireFrameCodec.readResponseFrame(conn.input, WireFrameCodec.MAX_CONTROL_BODY_BYTES)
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
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val protocolErr = err as? ProtocolException ?: mapSessionIoError(err)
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
        val cipher = AesGcmCipher.fromHex(secretKeyHex)
        val authGenerator = AuthHeaderGenerator(cipher = cipher, clock = clock)
        val connection = connectionFactory.connect(
            endpoint = endpoint,
            trustPolicy = tlsPolicy,
            connectTimeoutMs = connectTimeoutMs,
        )
        return WindSendSession(
            connection = connection,
            localDeviceName = localDeviceName,
            targetIp = endpoint.host,
            cipher = cipher,
            authGenerator = authGenerator,
            ioDispatcher = ioDispatcher,
        )
    }

    /**
     * Builds a direct-TLS [SessionConnector] for pooled multi-worker transfers using the same
     * pinned CA policy, SNI identity, and auth generator as single-shot RPCs.
     */
    fun directSessionConnector(
        profile: DeviceProfile,
        localDeviceName: String,
        connectTimeoutMs: Int = ClientTimeouts.DEFAULT_CONNECT_TIMEOUT_MS,
    ): SessionConnector = SessionConnector { preference ->
        if (preference == ConnectionPreference.ONLY_RELAY) {
            throw ProtocolException.RelayDeviceOffline(
                "Relay transport is not enabled for ${profile.name}",
            )
        }
        val session = openSession(
            endpoint = profile.endpoint,
            secretKeyHex = profile.secretKeyHex,
            tlsPolicy = profile.tlsPolicy,
            localDeviceName = localDeviceName,
            connectTimeoutMs = connectTimeoutMs,
        )
        OpenedSession(session = session, mode = ConnectionMode.DIRECT)
    }

    suspend fun ping(
        profile: DeviceProfile,
        localDeviceName: String,
        endpointOverride: DeviceEndpoint? = null,
        timeoutMs: Int = ClientTimeouts.DEFAULT_PROBE_TIMEOUT_MS,
        emitDiagnostics: Boolean = true,
    ) {
        val targetEndpoint = endpointOverride ?: profile.endpoint
        runTracedSession(
            actionName = "ping",
            profile = profile,
            endpoint = targetEndpoint,
            localDeviceName = localDeviceName,
            connectTimeoutMs = timeoutMs,
            emitDiagnostics = emitDiagnostics,
        ) { session, _ ->
            session.ping(readTimeoutMs = timeoutMs)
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
            endpoint = profile.endpoint,
            localDeviceName = localDeviceName,
            connectTimeoutMs = timeouts.connectMs,
            emitDiagnostics = true,
        ) { session, trace ->
            val payload = session.copy(readTimeoutMs = timeouts.clipboardReadMs)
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

                    is CopyPayload.Files -> mapOf(
                        "dataType" to "files",
                        "fileCount" to payload.items.size.toString(),
                        "totalBytes" to payload.totalFileSize.toString(),
                    )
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
            endpoint = profile.endpoint,
            localDeviceName = localDeviceName,
            connectTimeoutMs = timeouts.connectMs,
            emitDiagnostics = true,
            extraStartFields = mapOf("charLength" to text.length.toString()),
        ) { session, _ ->
            session.pasteText(text = text, readTimeoutMs = timeouts.readMs)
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
            endpoint = profile.endpoint,
            localDeviceName = localDeviceName,
            connectTimeoutMs = timeouts.connectMs,
            emitDiagnostics = true,
            extraStartFields = inputFields,
        ) { session, trace ->
            val result = session.syncClipboard(input = input, readTimeoutMs = timeouts.clipboardReadMs)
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

    private suspend fun <T> runTracedSession(
        actionName: String,
        profile: DeviceProfile,
        endpoint: DeviceEndpoint,
        localDeviceName: String,
        connectTimeoutMs: Int,
        emitDiagnostics: Boolean,
        extraStartFields: Map<String, String> = emptyMap(),
        block: suspend (WindSendSession, OperationTrace?) -> T,
    ): T {
        val startFields = LinkedHashMap<String, String>(extraStartFields.size + 1).apply {
            put("endpoint", endpoint.authority)
            putAll(extraStartFields)
        }
        val trace = if (emitDiagnostics) {
            diagnostics.startOperation(
                stage = DiagnosticStage.PROTOCOL,
                event = "rpc.$actionName.start",
                deviceId = profile.id,
                fields = startFields,
            )
        } else {
            null
        }

        return try {
            val session = openSession(
                endpoint = endpoint,
                secretKeyHex = profile.secretKeyHex,
                tlsPolicy = profile.tlsPolicy,
                localDeviceName = localDeviceName,
                connectTimeoutMs = connectTimeoutMs,
            )
            trace?.milestone(
                event = "rpc.$actionName.connected",
                fields = mapOf("sni" to (session.sniHost ?: "none")),
            )
            session.use { live ->
                val result = block(live, trace)
                trace?.complete(event = "rpc.$actionName.complete")
                result
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val protocolErr = err as? ProtocolException ?: mapSessionIoError(err)
            trace?.fail(
                errorKind = protocolErr.errorKind,
                event = "rpc.$actionName.failed",
                throwable = protocolErr,
                fields = mapOf("endpoint" to endpoint.authority),
            )
            throw protocolErr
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
