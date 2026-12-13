package com.doraemon.windsend.protocol.tls

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.crypto.HexEncoding
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transport.RouteAttempt
import com.doraemon.windsend.protocol.transport.TcpDialer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

interface TransportConnection : Closeable {
    val input: InputStream
    val output: OutputStream
    val peerCertificates: List<X509Certificate>
    val sniHost: String?

    fun setReadTimeoutMillis(timeoutMs: Int)
}

interface TlsConnectionFactory {
    suspend fun connect(
        endpoint: DeviceEndpoint,
        trustPolicy: TlsTrustPolicy,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        attempt: RouteAttempt = RouteAttempt(),
    ): TransportConnection

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS: Int = 2_000
    }
}

/**
 * Upgrades an already-connected plaintext TCP [Socket] (for example after a relay tunnel handshake)
 * to a pinned TLS [TransportConnection] using the same cached CA trust store and SNI policy.
 */
fun interface TlsSocketUpgrader {
    suspend fun upgradeToTls(
        socket: Socket,
        peerLabel: DeviceEndpoint,
        trustPolicy: TlsTrustPolicy.PinnedCa,
        handshakeTimeoutMs: Int,
    ): TransportConnection
}

/**
 * Pure-JVM / Android JSSE TLS connector supporting both strictly pinned CA connections and
 * bootstrap pairing connections.
 *
 * Compiled `SSLContext` + `TlsServerIdentity` entries are LRU-cached per CA PEM so repeated
 * high-frequency actions and LAN rediscovery probes avoid redundant KeyStore/PEM parsing.
 */
class JvmTlsSocketConnector(
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val maxCachedContexts: Int = DEFAULT_MAX_CACHED_CONTEXTS,
    private val tcpDialer: TcpDialer = TcpDialer(),
) : TlsConnectionFactory, TlsSocketUpgrader {
    private val cacheLock = Any()
    private val pinnedCache = object : LinkedHashMap<String, CompiledPinnedTls>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CompiledPinnedTls>): Boolean {
            return size > maxCachedContexts
        }
    }

    private val bootstrapContext: SSLContext by lazy { buildBootstrapSslContext() }

    override suspend fun connect(
        endpoint: DeviceEndpoint,
        trustPolicy: TlsTrustPolicy,
        connectTimeoutMs: Int,
        attempt: RouteAttempt,
    ): TransportConnection {
        require(connectTimeoutMs > 0) { "connectTimeoutMs must be > 0, got $connectTimeoutMs" }
        val activeSocket = AtomicReference<Closeable?>(null)
        val completed = AtomicBoolean(false)

        // Enter ioDispatcher before spawning the UNDISPATCHED cancellation watcher so socket close
        // on coroutine cancellation never runs on Android's Main thread.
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
                    val conn = when (trustPolicy) {
                        is TlsTrustPolicy.PinnedCa -> attempt.verify {
                            connectTls(endpoint, trustPolicy, connectTimeoutMs, activeSocket, attempt)
                        }
                        // Quick Pair authenticates the CA in the match response.
                        TlsTrustPolicy.BootstrapPairing -> connectTls(
                            endpoint, trustPolicy, connectTimeoutMs, activeSocket, attempt,
                        )
                    }
                    if (!completed.compareAndSet(false, true)) {
                        runCatching { conn.close() }
                        throw CancellationException("TLS connection cancelled during completion")
                    }
                    conn
                } catch (err: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (err is CancellationException || err is ProtocolException) throw err
                    throw mapTransportError(endpoint, err)
                } finally {
                    cancelWatcher.cancel()
                }
            }
        }
    }

    override suspend fun upgradeToTls(
        socket: Socket,
        peerLabel: DeviceEndpoint,
        trustPolicy: TlsTrustPolicy.PinnedCa,
        handshakeTimeoutMs: Int,
    ): TransportConnection {
        require(handshakeTimeoutMs > 0) { "handshakeTimeoutMs must be > 0, got $handshakeTimeoutMs" }
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(handshakeTimeoutMs.toLong())
        val activeSocket = AtomicReference<Closeable?>(socket)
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
                    val compiled = getOrCompilePinnedTls(trustPolicy.caCertificatePem)
                    val conn = wrapSocketWithTls(
                        tcpSocket = socket,
                        endpointPort = peerLabel.port,
                        compiledPinned = compiled,
                        fallbackHost = peerLabel.host,
                        deadlineNanos = deadlineNanos,
                        activeSocket = activeSocket,
                    )
                    if (!completed.compareAndSet(false, true)) {
                        runCatching { conn.close() }
                        throw CancellationException("TLS upgrade cancelled during completion")
                    }
                    conn
                } catch (err: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (err is CancellationException || err is ProtocolException) throw err
                    throw mapTransportError(peerLabel, err)
                } finally {
                    cancelWatcher.cancel()
                }
            }
        }
    }

    private suspend fun connectTls(
        endpoint: DeviceEndpoint,
        trustPolicy: TlsTrustPolicy,
        connectTimeoutMs: Int,
        activeSocket: AtomicReference<Closeable?>,
        attempt: RouteAttempt,
    ): TransportConnection {
        val deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(connectTimeoutMs.toLong())
        val compiledPinned = when (trustPolicy) {
            is TlsTrustPolicy.PinnedCa -> getOrCompilePinnedTls(trustPolicy.caCertificatePem)
            TlsTrustPolicy.BootstrapPairing -> null
        }

        val tcpSocket = tcpDialer.connect(endpoint, ConnectionMode.DIRECT, deadlineNanos, attempt, activeSocket::set)
        try {
            val remainingMs = remainingMillis(deadlineNanos)
            if (remainingMs <= 0) {
                throw SocketTimeoutException("TLS handshake deadline exceeded after TCP connect")
            }

            return wrapSocketWithTls(
                tcpSocket = tcpSocket,
                endpointPort = endpoint.port,
                compiledPinned = compiledPinned,
                fallbackHost = endpoint.host,
                deadlineNanos = deadlineNanos,
                activeSocket = activeSocket,
            )
        } catch (err: Throwable) {
            runCatching { tcpSocket.close() }
            throw err
        }
    }

    private fun wrapSocketWithTls(
        tcpSocket: Socket,
        endpointPort: Int,
        compiledPinned: CompiledPinnedTls?,
        fallbackHost: String,
        deadlineNanos: Long,
        activeSocket: AtomicReference<Closeable?>,
    ): TransportConnection {
        var sslSocket: SSLSocket? = null
        try {
            val peerHost: String
            val sniHostName: String?
            val context: SSLContext

            if (compiledPinned != null) {
                context = compiledPinned.sslContext
                peerHost = compiledPinned.identity.peerHost
                sniHostName = compiledPinned.identity.sniHostName
            } else {
                context = bootstrapContext
                peerHost = fallbackHost
                sniHostName = null
            }

            val wrapped = context.socketFactory.createSocket(
                tcpSocket,
                peerHost,
                endpointPort,
                true,
            ) as SSLSocket
            sslSocket = wrapped
            activeSocket.set(wrapped)

            val params = wrapped.sslParameters
            if (compiledPinned != null) {
                // JSSE/Conscrypt does not verify certificate SANs against peerHost unless HTTPS
                // endpoint identification is enabled explicitly.
                params.endpointIdentificationAlgorithm = HTTPS_ENDPOINT_ALGORITHM
                if (sniHostName != null) {
                    runCatching {
                        params.serverNames = listOf(SNIHostName(sniHostName))
                    }
                }
            }
            wrapped.sslParameters = params
            val remaining = remainingMillis(deadlineNanos)
            if (remaining == 0) throw SocketTimeoutException("TLS handshake deadline exceeded")
            wrapped.soTimeout = remaining
            wrapped.startHandshake()
            if (remainingMillis(deadlineNanos) == 0) throw SocketTimeoutException("TLS handshake deadline exceeded")

            val peerCerts = runCatching {
                wrapped.session.peerCertificates.filterIsInstance<X509Certificate>()
            }.getOrDefault(emptyList())

            return SslTransportConnection(
                socket = wrapped,
                peerCertificates = peerCerts,
                sniHost = sniHostName ?: peerHost,
            )
        } catch (err: Throwable) {
            runCatching { sslSocket?.close() }
            runCatching { tcpSocket.close() }
            throw err
        }
    }

    private fun getOrCompilePinnedTls(caPem: String): CompiledPinnedTls {
        val cacheKey = sha256Hex(caPem)
        synchronized(cacheLock) {
            pinnedCache[cacheKey]?.let { return it }
        }
        val certs = CertificateInspector.parsePemCertificates(caPem)
        val identity = SniSelector.selectIdentity(certs.first())
        val sslContext = buildPinnedSslContext(certs)
        val compiled = CompiledPinnedTls(
            sslContext = sslContext,
            identity = identity,
        )
        synchronized(cacheLock) {
            pinnedCache[cacheKey] = compiled
        }
        return compiled
    }

    private fun buildPinnedSslContext(trustedCas: List<X509Certificate>): SSLContext {
        return runCatching {
            val keyStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
                load(null, null)
                trustedCas.forEachIndexed { index, cert ->
                    setCertificateEntry("windsend-ca-$index", cert)
                }
            }
            val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
                init(keyStore)
            }
            SSLContext.getInstance(TLS_PROTOCOL).apply {
                init(null, tmf.trustManagers, SecureRandom())
            }
        }.getOrElse { err ->
            throw ProtocolException.TlsHandshake("Failed to build pinned TLS context", err)
        }
    }

    private fun buildBootstrapSslContext(): SSLContext {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                throw CertificateException("BootstrapPairing is client-only and does not authenticate peer clients")
            }

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                // Intentionally defers trust to MatchResponseBody CA verification during Quick Pair bootstrap.
                if (chain.isNullOrEmpty()) {
                    throw CertificateException("Remote pairing server presented an empty certificate chain")
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        return SSLContext.getInstance(TLS_PROTOCOL).apply {
            init(null, arrayOf(trustAll), SecureRandom())
        }
    }

    private fun remainingMillis(deadlineNanos: Long): Int {
        val remainingNanos = deadlineNanos - System.nanoTime()
        if (remainingNanos <= 0L) return 0
        return TimeUnit.NANOSECONDS.toMillis(remainingNanos).coerceAtLeast(1L).toInt()
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(value.toByteArray(StandardCharsets.UTF_8))
        return HexEncoding.encode(digest)
    }

    private fun mapTransportError(endpoint: DeviceEndpoint, err: Throwable): ProtocolException {
        return when (err) {
            is SocketTimeoutException -> ProtocolException.Timeout(
                "Timed out connecting to ${endpoint.authority}",
                err,
            )

            is SSLException, is CertificateException -> ProtocolException.TlsHandshake(
                "TLS handshake failed with ${endpoint.authority}: ${err.message ?: err::class.java.simpleName}",
                err,
            )

            is UnknownHostException, is SocketException, is IOException -> ProtocolException.NetworkUnreachable(
                "Failed to connect to ${endpoint.authority}: ${err.message ?: err::class.java.simpleName}",
                err,
            )

            else -> ProtocolException.NetworkUnreachable(
                "Unexpected transport error connecting to ${endpoint.authority}",
                err,
            )
        }
    }

    private data class CompiledPinnedTls(
        val sslContext: SSLContext,
        val identity: TlsServerIdentity,
    )

    companion object {
        private const val TLS_PROTOCOL: String = "TLS"
        private const val HTTPS_ENDPOINT_ALGORITHM: String = "HTTPS"
        private const val DEFAULT_MAX_CACHED_CONTEXTS: Int = 32
    }
}

private class SslTransportConnection(
    private val socket: SSLSocket,
    override val peerCertificates: List<X509Certificate>,
    override val sniHost: String?,
) : TransportConnection {
    override val input: InputStream = socket.inputStream
    override val output: OutputStream = socket.outputStream

    override fun setReadTimeoutMillis(timeoutMs: Int) {
        socket.soTimeout = timeoutMs
    }

    override fun close() {
        socket.close()
    }
}
