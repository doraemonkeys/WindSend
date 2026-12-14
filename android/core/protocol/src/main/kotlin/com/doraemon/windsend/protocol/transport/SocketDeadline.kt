package com.doraemon.windsend.protocol.transport

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.atomic.AtomicReference

/**
 * A relay reply and a TLS handshake can span many reads. SO_TIMEOUT alone restarts on every
 * read, so close the TCP socket on expiry even if the peer keeps sending partial frames.
 */
internal suspend fun <T : Any> ConnectionDeadline.withSocketDeadline(
    dispatcher: CoroutineDispatcher,
    initialSocket: Socket? = null,
    exchange: suspend ((Socket) -> Unit) -> T,
): T {
    val active = AtomicReference(initialSocket)
    fun close() {
        active.getAndSet(null)?.let { runCatching { it.close() } }
    }

    try {
        return withContext(dispatcher) {
            withTimeoutOrNull(requireMillis(TIMEOUT_MESSAGE).toLong()) {
                val owner = coroutineContext.job
                val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                    try {
                        awaitCancellation()
                    } finally {
                        if (owner.isCancelled) close()
                    }
                }
                try {
                    val result = exchange(active::set)
                    requireMillis(TIMEOUT_MESSAGE)
                    result
                } catch (err: Throwable) {
                    // A close from cancellation may surface as an IOException on the blocked thread.
                    currentCoroutineContext().ensureActive()
                    throw err
                } finally {
                    watcher.cancel()
                }
            } ?: throw SocketTimeoutException(TIMEOUT_MESSAGE)
        }
    } catch (err: Throwable) {
        // Cancellation can also win at the dispatcher handoff, after the watcher has stopped.
        withContext(NonCancellable + dispatcher) { close() }
        throw err
    }
}

private const val TIMEOUT_MESSAGE = "Relay socket deadline exceeded"
