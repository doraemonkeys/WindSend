package com.doraemon.windsend.protocol.sync

import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.client.mapSessionIoError
import com.doraemon.windsend.protocol.tls.TransportConnection
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Full-duplex frame transport active after `RouteAction.SUBSCRIBE_CLIPBOARD` upgrades a WindSend
 * TLS connection out of the ordinary request/response router loop.
 */
interface ClipboardSyncTransport : Closeable {
    val mode: ConnectionMode
    val sniHost: String?

    /**
     * Reads the next frame from the peer, invoking [onReadProgress] as chunks arrive so large
     * payloads do not trigger false silence timeouts. Returns `null` on clean EOF at frame boundary.
     */
    suspend fun readFrame(
        maxBodyBytes: Int,
        onReadProgress: () -> Unit = {},
    ): SyncFrame?

    /**
     * Serializes and flushes [frame] atomically on the underlying stream.
     */
    suspend fun writeFrame(frame: SyncFrame)
}

fun interface ClipboardSyncTransportConnector {
    suspend fun connect(): ClipboardSyncTransport
}

/**
 * Full-duplex [ClipboardSyncTransport] backed by an upgraded [TransportConnection].
 *
 * Clears the socket's read timeout (`soTimeout = 0`) because `windSend-rs` sends heartbeats only
 * after 30s of idle and relies on explicit liveness timers rather than short RPC read timeouts.
 */
class StreamClipboardSyncTransport(
    private val connection: TransportConnection,
    override val mode: ConnectionMode,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : ClipboardSyncTransport {
    private val writeMutex = Mutex()
    private val closed = AtomicBoolean(false)

    init {
        runCatching { connection.setReadTimeoutMillis(INFINITE_READ_TIMEOUT_MS) }
    }

    override val sniHost: String?
        get() = connection.sniHost

    override suspend fun readFrame(
        maxBodyBytes: Int,
        onReadProgress: () -> Unit,
    ): SyncFrame? = runCancellableTransportIo(
        onClosedBeforeStart = { null },
        onErrorAfterClose = { null },
    ) {
        SyncFrameCodec.readFrameOrNull(
            input = connection.input,
            maxBodyBytes = maxBodyBytes,
            onProgress = onReadProgress,
        )
    }

    override suspend fun writeFrame(frame: SyncFrame) {
        writeMutex.withLock {
            runCancellableTransportIo(
                onClosedBeforeStart = {
                    throw ProtocolException.NetworkUnreachable("Clipboard sync transport is already closed")
                },
                onErrorAfterClose = { err ->
                    if (err is ProtocolException) throw err else throw mapSessionIoError(err)
                },
            ) {
                SyncFrameCodec.writeFrame(connection.output, frame)
            }
        }
    }

    /**
     * Bridges coroutine cancellation (including `withTimeoutOrNull` during `subscribeAck` and
     * close-flush) onto the blocking `SSLSocket` (`soTimeout = 0`) by closing the transport on
     * [ioDispatcher], so socket teardown never runs on Android's Main thread.
     */
    private suspend fun <T> runCancellableTransportIo(
        onClosedBeforeStart: () -> T,
        onErrorAfterClose: (Throwable) -> T,
        block: () -> T,
    ): T {
        val completed = AtomicBoolean(false)
        return withContext(ioDispatcher) {
            if (closed.get()) return@withContext onClosedBeforeStart()
            coroutineScope {
                val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (completed.compareAndSet(false, true)) {
                            close()
                        }
                    }
                }
                try {
                    val result = block()
                    completed.set(true)
                    result
                } catch (err: Throwable) {
                    currentCoroutineContext().ensureActive()
                    if (err is CancellationException) throw err
                    if (closed.get()) return@coroutineScope onErrorAfterClose(err)
                    if (err is ProtocolException) throw err
                    throw mapSessionIoError(err)
                } finally {
                    completed.set(true)
                    cancelWatcher.cancel()
                }
            }
        }
    }

    override fun close() {
        if (closed.compareAndSet(false, true)) {
            runCatching { connection.close() }
        }
    }

    companion object {
        private const val INFINITE_READ_TIMEOUT_MS: Int = 0
    }
}
