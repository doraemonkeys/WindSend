package com.doraemon.windsend.protocol.relay

import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.crypto.HexEncoding
import com.doraemon.windsend.protocol.crypto.KeyDerivation
import com.doraemon.windsend.protocol.crypto.X25519
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TlsSocketUpgrader
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.ConnectionDeadline
import com.doraemon.windsend.protocol.transport.NetworkResult
import com.doraemon.windsend.protocol.transport.RouteOutcome
import com.doraemon.windsend.protocol.transport.RouteVerification
import com.doraemon.windsend.protocol.transport.TcpDialer
import com.doraemon.windsend.protocol.transport.requireSuccess
import com.doraemon.windsend.protocol.transport.withSocketDeadline
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64

data class RelayPingResult(
    val kdfCache: RelayKdfCache?,
)

interface RelayTransportConnector {
    suspend fun pingRelay(
        relayEndpoint: DeviceEndpoint,
        relaySecretKey: String?,
        cachedKdf: RelayKdfCache?,
        timeoutMs: Int,
    ): RelayPingResult

    suspend fun openRelayTunnel(
        profile: DeviceProfile,
        timeoutMs: Int,
        purpose: RelayTunnelPurpose = RelayTunnelPurpose.REQUIRED,
    ): NetworkResult<TransportConnection>
}

/**
 * Implements WindSend's Go relay handshake (X25519 ECDH + optional PBKDF2-HMAC-SHA256 KDF salt
 * negotiation) and bridges accepted tunnels directly into pinned end-to-end TLS via [tlsUpgrader].
 */
class RelayConnector(
    private val tlsUpgrader: TlsSocketUpgrader,
    private val diagnostics: DiagnosticRecorder,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val secureRandom: SecureRandom = SecureRandom(),
    private val tcpDialer: TcpDialer = TcpDialer(),
    private val nowNanos: () -> Long = System::nanoTime,
    private val waitForRetry: suspend (Long) -> Unit = { delay(it) },
    private val onKdfCacheUpdated: (DeviceProfile, RelayKdfCache) -> Unit = { _, _ -> },
) : RelayTransportConnector {

    override suspend fun pingRelay(
        relayEndpoint: DeviceEndpoint,
        relaySecretKey: String?,
        cachedKdf: RelayKdfCache?,
        timeoutMs: Int,
    ): RelayPingResult {
        require(timeoutMs > 0) { "timeoutMs must be > 0, got $timeoutMs" }
        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.HANDSHAKE,
            event = "relay.ping.start",
            opId = currentDiagnosticOpId(),
            fields = mapOf(
                "relayEndpoint" to relayEndpoint.authority,
                "hasPassword" to (relaySecretKey != null).toString(),
            ),
        )
        return try {
            val deadline = ConnectionDeadline.after(timeoutMs.toLong(), nowNanos)
            val result = exchange(relayEndpoint, deadline) { live ->
                live.use { socket ->
                    val handshake = performHandshakeBlocking(socket, relaySecretKey, cachedKdf, deadline)
                    socket.soTimeout = deadline.requireMillis("Relay ping timed out")
                    RelayWireCodec.writeHead(
                        output = socket.outputStream,
                        head = RelayReqHead(action = RelayAction.PING, dataLen = 0),
                        cipher = handshake.sessionCipher,
                    )
                    val resp = RelayWireCodec.readHead<RelayRespHead>(socket.inputStream, handshake.sessionCipher)
                    if (resp.code != RelayStatusCode.SUCCESS) {
                        throw ProtocolException.NetworkUnreachable(
                            resp.msg.ifBlank { "Relay ping rejected (code=${resp.code})" },
                        )
                    }
                    RelayPingResult(kdfCache = handshake.effectiveKdfCache)
                }
            }.requireSuccess()
            currentCoroutineContext().ensureActive()
            result.verification?.record(RouteOutcome.VERIFIED)
            trace.complete(event = "relay.ping.complete")
            result.value
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val protocolErr = err as? ProtocolException ?: mapRelayError(relayEndpoint, err)
            trace.fail(
                errorKind = protocolErr.errorKind,
                event = "relay.ping.failed",
                throwable = protocolErr,
                fields = mapOf("relayEndpoint" to relayEndpoint.authority),
            )
            throw protocolErr
        }
    }

    override suspend fun openRelayTunnel(
        profile: DeviceProfile,
        timeoutMs: Int,
        purpose: RelayTunnelPurpose,
    ): NetworkResult<TransportConnection> {
        require(timeoutMs > 0) { "timeoutMs must be > 0, got $timeoutMs" }
        val relayEndpoint = profile.relayEndpointOrNull
            ?: return NetworkResult.Failure(
                ProtocolException.RelayDeviceOffline("Relay server address is not configured for ${profile.name}"), null,
            )
        val routeId = RelayRouteId.fromSecretKeyHex(profile.secretKeyHex)
        val initialCache = profile.relayKdfCache

        val trace = diagnostics.startOperation(
            stage = DiagnosticStage.CONNECTION,
            event = "relay.tunnel.start",
            opId = currentDiagnosticOpId(),
            deviceId = profile.id,
            fields = mapOf(
                "relayEndpoint" to relayEndpoint.authority,
                "hasPassword" to (profile.relaySecretKey != null).toString(),
                "hasCachedSalt" to (initialCache != null).toString(),
                "purpose" to purpose.name,
                "initialTimeoutMs" to timeoutMs.toString(),
            ),
        )

        val budget = RelayTunnelBudget(timeoutMs, nowNanos)
        var deadline = budget.firstAttempt
        var retryCount = 0
        var derived: RelayKdfCache? = null

        var networkGeneration: Long? = null
        suspend fun connectOnce(deadline: ConnectionDeadline): NetworkResult.Success<TransportConnection> {
            val result = exchange(relayEndpoint, deadline) { socket ->
                val handshake = performHandshakeBlocking(socket, profile.relaySecretKey, derived ?: initialCache, deadline)
                // A verified salt remains useful even when the desktop is busy or offline.
                handshake.updatedKdfCache?.let { derived = it }
                requestBridge(socket, routeId, handshake.sessionCipher, deadline)
                // Start the TLS window at bridge acceptance, before dispatching back to the caller.
                BridgedSocket(socket, budget.tlsDeadline(deadline))
            }
            networkGeneration = result.networkGeneration
            val bridge = result.requireSuccess()
            val (rawSocket, tlsDeadline) = bridge.value
            try {
                trace.milestone(
                    event = "relay.tunnel.bridged",
                    fields = mapOf(
                        "attempt" to (retryCount + 1).toString(),
                        "tlsRemainingMs" to tlsDeadline.remainingMillis().toString(),
                    ),
                )
                val tls = tlsUpgrader.upgradeToTls(rawSocket, relayEndpoint, profile.tlsPolicy, tlsDeadline)
                currentCoroutineContext().ensureActive()
                bridge.verification?.record(RouteOutcome.VERIFIED)
                return NetworkResult.Success(tls, bridge.networkGeneration)
            } catch (err: Throwable) {
                withContext(NonCancellable + ioDispatcher) { runCatching { rawSocket.close() } }
                throw err
            }
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val upgraded = try {
                    connectOnce(deadline)
                } catch (busy: ProtocolException.RelayDeviceBusy) {
                    val delayMs = budget.retryDelayMillis(purpose, retryCount) ?: throw busy
                    retryCount++
                    trace.milestone(
                        event = "relay.tunnel.busy_retry",
                        fields = mapOf(
                            "nextAttempt" to (retryCount + 1).toString(),
                            "delayMs" to delayMs.toString(),
                        ),
                    )
                    waitForRetry(delayMs)
                    deadline = budget.retryDeadline()
                    continue
                }
                try {
                    currentCoroutineContext().ensureActive()
                    trace.complete(
                        event = "relay.tunnel.complete",
                        fields = mapOf(
                            "attempt" to (retryCount + 1).toString(),
                            "sni" to (upgraded.value.sniHost ?: "none"),
                        ),
                    )
                    return upgraded
                } catch (err: Throwable) {
                    withContext(NonCancellable + ioDispatcher) { runCatching { upgraded.value.close() } }
                    throw err
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Throwable) {
            val protocolErr = err as? ProtocolException ?: mapRelayError(relayEndpoint, err)
            trace.fail(
                errorKind = protocolErr.errorKind,
                event = "relay.tunnel.failed",
                throwable = protocolErr,
                fields = mapOf("attempts" to (retryCount + 1).toString()),
            )
            return NetworkResult.Failure(protocolErr, networkGeneration)
        } finally {
            derived?.let { cache ->
                // The application owns disk I/O. A cache notification cannot invalidate a tunnel.
                runCatching { onKdfCacheUpdated(profile, cache) }.onFailure {
                    trace.milestone(
                        event = "relay.kdf.enqueue_failed",
                        level = DiagnosticLevel.WARN,
                        fields = mapOf("cause" to it.javaClass.simpleName),
                    )
                }
            }
        }
    }

    // Only errors communicating with the relay can invalidate its path. Desktop TLS happens
    // outside this scope, and an explicit negative reply carries no path evidence.
    private suspend fun <T : Any> exchange(
        endpoint: DeviceEndpoint,
        deadline: ConnectionDeadline,
        block: (Socket) -> T,
    ): NetworkResult<T> {
        var networkGeneration: Long? = null
        var verification: RouteVerification? = null
        return try {
            deadline.withSocketDeadline(ioDispatcher) { track ->
                val target = tcpDialer.selectTarget(endpoint, ConnectionMode.RELAY, deadline)
                networkGeneration = target.identity.networkGeneration
                val tcp = tcpDialer.connect(target, trackSocket = track)
                networkGeneration = tcp.networkGeneration
                verification = tcp.verification
                NetworkResult.Success(block(tcp.value), tcp.networkGeneration, tcp.verification)
            }
        } catch (err: Throwable) {
            currentCoroutineContext().ensureActive()
            if (err is CancellationException) throw err
            if (err is IOException || err is ProtocolException.Framing) verification?.record(RouteOutcome.FAILED)
            NetworkResult.Failure(err as? ProtocolException ?: mapRelayError(endpoint, err), networkGeneration)
        }
    }

    private fun requestBridge(socket: Socket, routeId: String, cipher: AesGcmCipher, deadline: ConnectionDeadline) {
        socket.soTimeout = deadline.requireMillis("Relay request timed out")
        RelayWireCodec.writeActionWithBody(
            output = socket.outputStream,
            action = RelayAction.RELAY,
            body = RelayTargetReq(id = routeId),
            cipher = cipher,
        )
        val resp = RelayWireCodec.readHead<RelayRespHead>(socket.inputStream, cipher)
        deadline.requireMillis("Relay request timed out")
        when (resp.code) {
            RelayStatusCode.SUCCESS -> Unit
            RelayStatusCode.DEVICE_OFFLINE -> throw ProtocolException.RelayDeviceOffline(
                resp.msg.ifBlank { "Target device is offline on relay server" },
            )
            RelayStatusCode.DEVICE_BUSY -> throw ProtocolException.RelayDeviceBusy(
                resp.msg.ifBlank { "Target device relay connections are busy" },
            )
            RelayStatusCode.AUTH_FAILED -> throw ProtocolException.RelayAuthFailed(
                resp.msg.ifBlank { "Relay authentication failed" },
            )
            else -> throw ProtocolException.NetworkUnreachable(
                resp.msg.ifBlank { "Relay rejected request (code=${resp.code})" },
            )
        }
    }

    private fun performHandshakeBlocking(
        socket: Socket,
        relaySecretKey: String?,
        initialCache: RelayKdfCache?,
        deadline: ConnectionDeadline,
    ): HandshakeOutcome {
        var currentCache = initialCache
        var updatedCache: RelayKdfCache? = null

        var attempt = buildHandshakeRequest(relaySecretKey = relaySecretKey, kdfCache = currentCache)
        socket.soTimeout = deadline.requireMillis("Relay handshake timed out")
        RelayWireCodec.writeHead(socket.outputStream, attempt.req, cipher = null)
        var resp = RelayWireCodec.readHead<RelayHandshakeResp>(socket.inputStream, cipher = null)

        if (resp.code == RelayStatusCode.KDF_SALT_MISMATCH) {
            if (relaySecretKey == null) {
                throw ProtocolException.RelayAuthFailed(
                    resp.msg.ifBlank { "Relay server requires a secret key" },
                )
            }
            val newSaltB64 = resp.kdfSaltB64?.takeIf { it.isNotBlank() }
                ?: throw ProtocolException.Framing("Relay server returned KDF salt mismatch without salt")
            val saltBytes = runCatching { Base64.getDecoder().decode(newSaltB64) }.getOrElse { err ->
                throw ProtocolException.Framing("Invalid Base64 KDF salt from relay server", err)
            }
            val derivedKey = KeyDerivation.deriveAes192Key(password = relaySecretKey, salt = saltBytes)
            val newCache = RelayKdfCache(
                saltB64 = newSaltB64,
                kdfSecretB64 = Base64.getEncoder().encodeToString(derivedKey),
            )
            currentCache = newCache
            updatedCache = newCache

            attempt = buildHandshakeRequest(relaySecretKey = relaySecretKey, kdfCache = currentCache)
            socket.soTimeout = deadline.requireMillis("Relay handshake retry timed out")
            RelayWireCodec.writeHead(socket.outputStream, attempt.req, cipher = null)
            resp = RelayWireCodec.readHead(socket.inputStream, cipher = null)
        }

        when (resp.code) {
            RelayStatusCode.SUCCESS -> Unit
            RelayStatusCode.AUTH_FAILED -> throw ProtocolException.RelayAuthFailed(
                resp.msg.ifBlank { "Invalid relay secret key" },
            )
            RelayStatusCode.KDF_SALT_MISMATCH -> throw ProtocolException.RelaySaltMismatch(
                newSaltB64 = resp.kdfSaltB64.orEmpty(),
                message = resp.msg.ifBlank { "Relay KDF salt mismatch persisted after retry" },
            )
            else -> throw ProtocolException.Framing(
                resp.msg.ifBlank { "Relay handshake failed with code ${resp.code}" },
            )
        }

        val rawPeerPub = runCatching { Base64.getDecoder().decode(resp.ecdhPublicKeyB64) }.getOrElse { err ->
            throw ProtocolException.Framing("Invalid Base64 ECDH public key in relay response", err)
        }
        val peerPubBytes = attempt.kdfCipher?.decrypt(rawPeerPub, AUTH_AAD_BYTES) ?: rawPeerPub
        val sharedSecret = X25519.sharedSecret(attempt.keyPair.privateKey, peerPubBytes)
        val sessionKey = KeyDerivation.hashToAes192Key(sharedSecret)
        return HandshakeOutcome(
            sessionCipher = AesGcmCipher(sessionKey, secureRandom),
            effectiveKdfCache = currentCache,
            updatedKdfCache = updatedCache,
        )
    }

    private fun buildHandshakeRequest(
        relaySecretKey: String?,
        kdfCache: RelayKdfCache?,
    ): HandshakeAttempt {
        val keyPair = X25519.generateKeyPair(secureRandom)
        val pubKeyB64 = Base64.getEncoder().encodeToString(keyPair.publicKey)

        if (relaySecretKey == null) {
            return HandshakeAttempt(
                req = RelayHandshakeReq(ecdhPublicKeyB64 = pubKeyB64),
                keyPair = keyPair,
                kdfCipher = null,
            )
        }

        val kdfKeyBytes = kdfCache?.let {
            runCatching { Base64.getDecoder().decode(it.kdfSecretB64) }
                .getOrNull()
                ?.takeIf { bytes -> bytes.size == KeyDerivation.AES_192_KEY_BYTES }
        }

        if (kdfKeyBytes == null) {
            // Password is configured, but server salt is unknown yet: send placeholder auth fields so
            // the relay server replies with KDF_SALT_MISMATCH carrying the current salt.
            return HandshakeAttempt(
                req = RelayHandshakeReq(
                    authFieldB64 = Base64.getEncoder().encodeToString(FETCH_SALT_PLACEHOLDER),
                    authAAD = randomHex(AUTH_RANDOM_BYTES),
                    ecdhPublicKeyB64 = pubKeyB64,
                ),
                keyPair = keyPair,
                kdfCipher = null,
            )
        }
        val activeSaltB64 = kdfCache.saltB64

        val kdfCipher = AesGcmCipher(kdfKeyBytes, secureRandom)
        val selector = KeyDerivation.keySelectorHex(kdfKeyBytes)
        val authAad = randomHex(AUTH_RANDOM_BYTES)
        val authPlain = ("AUTH" + randomHex(AUTH_RANDOM_BYTES)).toByteArray(StandardCharsets.UTF_8)
        val encryptedAuth = kdfCipher.encrypt(authPlain, authAad.toByteArray(StandardCharsets.UTF_8))

        return HandshakeAttempt(
            req = RelayHandshakeReq(
                secretKeySelector = selector,
                authFieldB64 = Base64.getEncoder().encodeToString(encryptedAuth),
                authAAD = authAad,
                kdfSaltB64 = activeSaltB64,
                ecdhPublicKeyB64 = pubKeyB64,
            ),
            keyPair = keyPair,
            kdfCipher = kdfCipher,
        )
    }

    private fun randomHex(byteCount: Int): String {
        val bytes = ByteArray(byteCount)
        secureRandom.nextBytes(bytes)
        return HexEncoding.encode(bytes)
    }

    private fun mapRelayError(endpoint: DeviceEndpoint, err: Throwable): ProtocolException {
        return when (err) {
            is SocketTimeoutException -> ProtocolException.Timeout(
                "Timed out communicating with relay ${endpoint.authority}",
                err,
            )

            is UnknownHostException, is SocketException, is IOException -> ProtocolException.NetworkUnreachable(
                "Relay connection failed (${endpoint.authority}): ${err.message ?: err::class.java.simpleName}",
                err,
            )

            else -> ProtocolException.NetworkUnreachable(
                "Unexpected relay error (${endpoint.authority}): ${err.message ?: err::class.java.simpleName}",
                err,
            )
        }
    }

    private data class BridgedSocket(val socket: Socket, val tlsDeadline: ConnectionDeadline)

    private data class HandshakeAttempt(
        val req: RelayHandshakeReq,
        val keyPair: com.doraemon.windsend.protocol.crypto.X25519KeyPair,
        val kdfCipher: AesGcmCipher?,
    )

    private data class HandshakeOutcome(
        val sessionCipher: AesGcmCipher,
        val effectiveKdfCache: RelayKdfCache?,
        val updatedKdfCache: RelayKdfCache?,
    )

    private companion object {
        const val AUTH_RANDOM_BYTES: Int = 8
        private val AUTH_AAD_BYTES: ByteArray = "AUTH".toByteArray(StandardCharsets.UTF_8)
        private val FETCH_SALT_PLACEHOLDER: ByteArray = "fetch_salt".toByteArray(StandardCharsets.UTF_8)
    }
}
