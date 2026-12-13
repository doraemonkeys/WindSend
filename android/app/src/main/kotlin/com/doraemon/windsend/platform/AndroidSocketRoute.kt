package com.doraemon.windsend.platform

import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import androidx.annotation.RequiresApi
import com.doraemon.windsend.protocol.transport.BlockingDns
import com.doraemon.windsend.protocol.transport.SocketRoute
import java.net.InetAddress
import java.net.Socket
import java.net.UnknownHostException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.suspendCancellableCoroutine

internal data class AndroidSocketRoute(val network: Network, val type: LinkType) : SocketRoute {
    override val name: String get() = type.name.lowercase()
    override fun bind(socket: Socket) = network.bindSocket(socket)

    override suspend fun resolve(host: String): InetAddress =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolveCancellable(network, host)
        } else {
            legacyDns.resolveOnNetwork(host, network) { network.getByName(host) }
        }

    private companion object {
        val legacyDns = BlockingDns()
    }
}

@RequiresApi(Build.VERSION_CODES.Q)
private suspend fun resolveCancellable(network: Network, host: String): InetAddress =
    suspendCancellableCoroutine { continuation ->
        val signal = CancellationSignal()
        continuation.invokeOnCancellation { signal.cancel() }
        DnsResolver.getInstance().query(
            network, host, DnsResolver.FLAG_EMPTY, Dispatchers.IO.asExecutor(), signal,
            object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) {
                    val address = answer.firstOrNull()
                    if (address != null) continuation.resume(address)
                    else continuation.resumeWithException(UnknownHostException("Empty network DNS answer (rcode=$rcode)"))
                }

                override fun onError(error: DnsResolver.DnsException) {
                    continuation.resumeWithException(UnknownHostException("Network DNS lookup failed").apply { initCause(error) })
                }
            },
        )
    }
