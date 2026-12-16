package com.doraemon.windsend.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Switching apps leaves remote writes enabled. A child page ends access to the clipboard
 * without cancelling the protocol loop, which still owes the peer a receipt.
 */
internal class SyncClipboardVisit {
    private val lifetime = Job()

    // A separate job for each visit prevents a slow image from publishing after a quick
    // round trip. The caller still owns completion, including cancellation of the session.
    suspend fun <T : Any> whileActive(action: suspend () -> T): T? = coroutineScope {
        val pending = async(start = CoroutineStart.LAZY) { action() }
        val registration = lifetime.invokeOnCompletion { pending.cancel() }
        try {
            pending.await()
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (lifetime.isActive) throw cancelled
            null
        } finally {
            registration.dispose()
        }
    }

    fun end() = lifetime.cancel()
}
