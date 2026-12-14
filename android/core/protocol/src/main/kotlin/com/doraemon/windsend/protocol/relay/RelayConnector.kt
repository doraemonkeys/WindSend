package com.doraemon.windsend.protocol.relay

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
import com.doraemon.windsend.protocol.transport.RouteAttempt
import com.doraemon.windsend.protocol.transport.TcpDialer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

data class RelayPingResult(
    val kdfCache: RelayKdfCache?,
)

interface RelayTransportConnector {
    suspend fun pingRelay(
        relayEndpoint: DeviceEndpoint,
        relaySecretKey: String?,
        cachedKdf: RelayKdfCache?,
        timeoutMs: Int,
        onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit = {},
    ): RelayPingResult

    suspend fun openRelayTunnel(
        profile: DeviceProfile,
        attempt: RouteAttempt = RouteAttempt(),
        timeoutMs: Int,
        purpose: RelayTunnelPurpose = RelayTunnelPurpose.REQUIRED,
        onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit = {},
    ): TransportConnection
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
    private val maxBusyRetries: Int = DEFAULT_MAX_BUSY_RETRIES,
    private val busyRetryDelayMs: Long = DEFAULT_BUSY_RETRY_DELAY_MS,
    private val tcpDialer: TcpDialer = TcpDialer(),
) : RelayTransportConnector {

    override suspend fun pingRelay(
        relayEndpoint: DeviceEndpoint,
        relaySecretKey: String?,
        cachedKdf: RelayKdfCache?,
        timeoutMs: Int,
        onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit,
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
            val result = withCancellableSocket(relayEndpoint, timeoutMs) { socket, deadlineNanos ->
                val handshake = performHandshakeBlocking(
                    socket = socket,
                    relaySecretKey = relaySecretKey,
                    initialCache = cachedKdf,
                    deadlineNanos = deadlineNanos,
                )
                handshake.updatedKdfCache?.let { updated ->
                    withContext(NonCancellable) {
                        runCatching { onKdfCacheUpdated(updated) }
                    }
                }
                socket.soTimeout = requireRemainingMillis(deadlineNanos, "Relay ping timed out")
                RelayWireCodec.writeHead(
                    output = socket.outputStream,
                    head = RelayReqHead(action = RelayAction.PING, dataLen = 0),
                    cipher = handshake.sessionCipher,
                )
                val resp = RelayWireCodec.readHead<RelayRespHead>(
                    input = socket.inputStream,
                    cipher = handshake.sessionCipher,
                )
                if (resp.code != RelayStatusCode.SUCCESS) {
                    throw ProtocolException.NetworkUnreachable(
                        resp.msg.ifBlank { "Relay ping rejected (code=${resp.code})" },
                    )
                }
                RelayPingResult(kdfCache = handshake.effectiveKdfCache)
            }
            trace.complete(event = "relay.ping.complete")
            result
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
        attempt: RouteAttempt,
        timeoutMs: Int,
        purpose: RelayTunnelPurpose,
        onKdfCacheUpdated: suspend (RelayKdfCache) -> Unit,
    ): TransportConnection {
        require(timeoutMs > 0) { "timeoutMs must be > 0, got $timeoutMs" }
        val relayEndpoint = profile.relayEndpointOrNull
            ?: throw ProtocolException.RelayDeviceOffline(
                "Relay server address is not configured for ${profile.name}",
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
            ),
        )

        val started = System.nanoTime()
        val budget = RelayTunnelBudget(timeoutMs, started)
        var deadlineNanos = budget.deadlineNanos(started)
        var retryCount = 0
        // Reuse new salt immediately. Disk persistence must not consume the window for TLS or recovery.
        val derived = AtomicReference<RelayKdfCache?>(null)
        suspend fun persistCache() {
            val cache = derived.getAndSet(null) ?: return
            withContext(NonCancellable) { runCatching { onKdfCacheUpdated(cache) } }
        }

        suspend fun connectOnce(number: Int, deadlineNanos: Long): TransportConnection = attempt.verify {
            val rawSocket = openBridgedSocketOnce(
                attempt = attempt,
                relayEndpoint = relayEndpoint,
                routeId = routeId,
                relaySecretKey = profile.relaySecretKey,
                initialCache = derived.get() ?: initialCache,
                deadlineNanos = deadlineNanos,
                onHandshakeKdfUpdated = derived::set,
            )
            try {
                trace.milestone(
                    event = "relay.tunnel.bridged",
                    fields = mapOf("attempt" to number.toString()),
                )
                tlsUpgrader.upgradeToTls(
                    socket = rawSocket,
                    peerLabel = relayEndpoint,
                    trustPolicy = profile.tlsPolicy,
                    handshakeTimeoutMs = budget.tlsTimeoutMs(deadlineNanos, System.nanoTime()),
                )
            } catch (err: Throwable) {
                withContext(NonCancellable + ioDispatcher) { runCatching { rawSocket.close() } }
                throw err
            }
        }

        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                val upgraded = try {
                    connectOnce(retryCount + 1, deadlineNanos)
                } catch (busy: ProtocolException.RelayDeviceBusy) {
                    if (purpose == RelayTunnelPurpose.EXPANSION || retryCount >= maxBusyRetries ||
                        !budget.canRetryAfter(busyRetryDelayMs, System.nanoTime())
                    ) throw busy
                    retryCount++
                    trace.milestone(
                        event = "relay.tunnel.busy_retry",
                        fields = mapOf(
                            "nextAttempt" to (retryCount + 1).toString(),
                            "delayMs" to busyRetryDelayMs.toString(),
                        ),
                    )
                    delay(busyRetryDelayMs)
                    deadlineNanos = budget.deadlineNanos(System.nanoTime())
                    continue
                }
                try {
                    persistCache()
                    currentCoroutineContext().ensureActive()
                    trace.complete(
                        event = "relay.tunnel.complete",
                        fields = mapOf(
                            "attempt" to (retryCount + 1).toString(),
                            "sni" to (upgraded.sniHost ?: "none"),
                        ),
                    )
                    return upgraded
                } catch (err: Throwable) {
                    withContext(NonCancellable + ioDispatcher) { runCatching { upgraded.close() } }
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
            throw protocolErr
        } finally {
            persistCache()
        }
    }

    private suspend fun openBridgedSocketOnce(
        attempt: RouteAttempt,
        relayEndpoint: DeviceEndpoint,
        routeId: String,
        relaySecretKey: String?,
        initialCache: RelayKdfCache?,
        deadlineNanos: Long,
        onHandshakeKdfUpdated: (RelayKdfCache) -> Unit,
    ): Socket {
        val activeSocket = AtomicReference<Closeable?>(null)
        val handedOff = AtomicBoolean(false)

        return withContext(ioDispatcher) {
            coroutineScope {
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (handedOff.compareAndSet(false, true)) {
                            runCatching { activeSocket.getAndSet(null)?.close() }
                        }
                    }
                }

                try {
                    val socket = tcpDialer.connect(relayEndpoint, ConnectionMode.RELAY, deadlineNanos, attempt, activeSocket::set)
                    try {
                        val handshake = performHandshakeBlocking(
                            socket = socket,
                            relaySecretKey = relaySecretKey,
                            initialCache = initialCache,
                            deadlineNanos = deadlineNanos,
                        )
                        // Handshake succeeded and server verified our PBKDF2-derived key: capture
                        // the salt cache before sending RELAY so DEVICE_BUSY / DEVICE_OFFLINE never
                        // forces redundant PBKDF2 re-derivation on retry or next request.
                        handshake.updatedKdfCache?.let(onHandshakeKdfUpdated)
                        socket.soTimeout = requireRemainingMillis(deadlineNanos, "Relay request timed out")
                        RelayWireCodec.writeActionWithBody(
                            output = socket.outputStream,
                            action = RelayAction.RELAY,
                            body = RelayTargetReq(id = routeId),
                            cipher = handshake.sessionCipher,
                        )
                        val resp = RelayWireCodec.readHead<RelayRespHead>(
                            input = socket.inputStream,
                            cipher = handshake.sessionCipher,
                        )
                        when (resp.code) {
                            RelayStatusCode.SUCCESS -> {
                                if (!handedOff.compareAndSet(false, true)) {
                                    runCatching { socket.close() }
                                    throw CancellationException("Relay tunnel cancelled during handoff")
                                }
                                socket
                            }

                            RelayStatusCode.DEVICE_OFFLINE -> {
                                throw ProtocolException.RelayDeviceOffline(
                                    resp.msg.ifBlank { "Target device is offline on relay server" },
                                )
                            }

                            RelayStatusCode.DEVICE_BUSY -> {
                                throw ProtocolException.RelayDeviceBusy(
                                    resp.msg.ifBlank { "Target device relay connections are busy" },
                                )
                            }

                            RelayStatusCode.AUTH_FAILED -> {
                                throw ProtocolException.RelayAuthFailed(
                                    resp.msg.ifBlank { "Relay authentication failed" },
                                )
                            }

                            else -> {
                                throw ProtocolException.NetworkUnreachable(
                                    resp.msg.ifBlank { "Relay rejected request (code=${resp.code})" },
                                )
                            }
                        }
                    } catch (err: Throwable) {
                        runCatching { socket.close() }
                        throw err
                    }
                } catch (err: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (err is CancellationException || err is ProtocolException) throw err
                    throw mapRelayError(relayEndpoint, err)
                } finally {
                    cancelWatcher.cancel()
                }
            }
        }
    }

    private suspend fun <T> withCancellableSocket(
        endpoint: DeviceEndpoint,
        timeoutMs: Int,
        block: suspend (Socket, Long) -> T,
    ): T {
        val activeSocket = AtomicReference<Closeable?>(null)
        val completed = AtomicBoolean(false)

        return withContext(ioDispatcher) {
            coroutineScope {
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (completed.compareAndSet(false, true)) {
                            runCatching { activeSocket.getAndSet(null)?.close() }
                        }
                    }
                }

                try {
                    val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
                    val attempt = RouteAttempt()
                    attempt.verify {
                        tcpDialer.connect(endpoint, ConnectionMode.RELAY, deadlineNanos, attempt, activeSocket::set).use { live ->
                            val out = block(live, deadlineNanos)
                            completed.set(true)
                            out
                        }
                    }
                } catch (err: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (err is CancellationException || err is ProtocolException) throw err
                    throw mapRelayError(endpoint, err)
                } finally {
                    cancelWatcher.cancel()
                }
            }
        }
    }

    private fun performHandshakeBlocking(
        socket: Socket,
        relaySecretKey: String?,
        initialCache: RelayKdfCache?,
        deadlineNanos: Long,
    ): HandshakeOutcome {
        var currentCache = initialCache
        var updatedCache: RelayKdfCache? = null

        var attempt = buildHandshakeRequest(relaySecretKey = relaySecretKey, kdfCache = currentCache)
        socket.soTimeout = requireRemainingMillis(deadlineNanos, "Relay handshake timed out")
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
            socket.soTimeout = requireRemainingMillis(deadlineNanos, "Relay handshake retry timed out")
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

    private fun remainingMillis(deadlineNanos: Long): Int {
        val diff = deadlineNanos - System.nanoTime()
        if (diff <= 0L) return 0
        return TimeUnit.NANOSECONDS.toMillis(diff).coerceAtLeast(1L).toInt()
    }

    private fun requireRemainingMillis(deadlineNanos: Long, message: String): Int {
        val remaining = remainingMillis(deadlineNanos)
        if (remaining <= 0) {
            throw SocketTimeoutException(message)
        }
        return remaining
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

    companion object {
        const val DEFAULT_MAX_BUSY_RETRIES: Int = 2
        const val DEFAULT_BUSY_RETRY_DELAY_MS: Long = 500L
        private const val AUTH_RANDOM_BYTES: Int = 8
        private val AUTH_AAD_BYTES: ByteArray = "AUTH".toByteArray(StandardCharsets.UTF_8)
        private val FETCH_SALT_PLACEHOLDER: ByteArray = "fetch_salt".toByteArray(StandardCharsets.UTF_8)
    }
}
