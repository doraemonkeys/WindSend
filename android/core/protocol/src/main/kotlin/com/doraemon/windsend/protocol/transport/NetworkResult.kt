package com.doraemon.windsend.protocol.transport

import com.doraemon.windsend.protocol.ProtocolException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.io.IOException

/** No network was observed if setup failed before route selection. Cancellation always propagates. */
sealed interface NetworkResult<out T> {
    val networkGeneration: Long?

    class Success<T> internal constructor(
        val value: T,
        override val networkGeneration: Long,
        // Bootstrap TLS can defer path verification until the matching response is validated.
        internal val verification: RouteVerification?,
    ) : NetworkResult<T> {
        constructor(value: T, networkGeneration: Long) : this(value, networkGeneration, null)
    }

    class Failure(val error: ProtocolException, override val networkGeneration: Long?) : NetworkResult<Nothing>

    fun getOrThrow(): T = requireSuccess().value
}

internal fun <T> NetworkResult<T>.requireSuccess(): NetworkResult.Success<T> = when (this) {
    is NetworkResult.Success -> this
    is NetworkResult.Failure -> throw error
}

internal inline fun <T, R> NetworkResult<T>.map(transform: (T) -> R): NetworkResult<R> = when (this) {
    is NetworkResult.Failure -> this
    is NetworkResult.Success -> try {
        NetworkResult.Success(transform(value), networkGeneration, verification)
    } catch (err: ProtocolException) {
        NetworkResult.Failure(err, networkGeneration)
    }
}

/** Only a winner on the original network can teach the next dial. */
internal class RouteVerification(
    private val routes: TcpRoutes,
    private val plan: RoutePlan,
    private val path: Path,
) {
    suspend fun record(outcome: RouteOutcome) {
        if (currentCoroutineContext().isActive) routes.record(plan, path, outcome)
    }
}

internal suspend inline fun <T> RouteVerification?.verify(
    onFailure: (Throwable) -> RouteOutcome = { if (it is IOException) RouteOutcome.FAILED else RouteOutcome.INCONCLUSIVE },
    block: () -> T,
): T {
    if (this == null) return block()
    val result = try {
        block()
    } catch (err: Throwable) {
        // Closing a socket to cancel a blocked handshake can surface as an IOException.
        currentCoroutineContext().ensureActive()
        record(onFailure(err))
        throw err
    }
    record(RouteOutcome.VERIFIED)
    return result
}
