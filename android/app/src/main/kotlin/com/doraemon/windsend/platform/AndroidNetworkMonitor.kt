package com.doraemon.windsend.platform

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight Android `ConnectivityManager` observer feeding [NetworkSnapshot] into
 * [com.doraemon.windsend.protocol.client.TransportRouter].
 *
 * Design notes:
 * - Registration runs off-main (from `AppGraph`'s background scope) so cold start never blocks on
 *   system ConnectivityService Binder IPC.
 * - Any transition in active network identity or LAN transport availability bumps `generation`,
 *   immediately invalidating stale direct-unreachable caches when returning to Wi-Fi.
 */
class AndroidNetworkMonitor(
    private val context: Context,
    private val diagnostics: DiagnosticRecorder,
) : NetworkEnvironmentProvider {
    private val generationCounter = AtomicLong(0L)
    private val lastActiveNetworkKey = AtomicReference<String?>(null)
    private val snapshotRef = AtomicReference(NetworkSnapshot(generation = 0L, hasLanTransport = true))
    private val initialSnapshotReady = CompletableDeferred<Unit>()

    @Volatile
    private var registered = false

    suspend fun awaitInitialSnapshot() {
        if (initialSnapshotReady.isCompleted) return
        initialSnapshotReady.await()
    }

    fun registerAsync() {
        if (registered) {
            initialSnapshotReady.complete(Unit)
            return
        }
        val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        if (manager == null) {
            initialSnapshotReady.complete(Unit)
            return
        }
        try {
            // Publish the initial active-network snapshot before registering callbacks so cold
            // cellular Direct Share skips dead 2s LAN dials without waiting on callback registration.
            refreshFromActiveNetwork(manager, emitLog = false)
        } finally {
            initialSnapshotReady.complete(Unit)
        }

        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                refreshFromActiveNetwork(manager, emitLog = true)
            }

            override fun onLost(network: Network) {
                refreshFromActiveNetwork(manager, emitLog = true)
            }

            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                refreshFromActiveNetwork(manager, emitLog = true)
            }
        }
        runCatching {
            manager.registerDefaultNetworkCallback(callback)
            registered = true
        }.onFailure { err ->
            diagnostics.record(
                level = DiagnosticLevel.WARN,
                stage = DiagnosticStage.CONNECTION,
                event = "network_monitor.register_failed",
                fields = mapOf("error" to (err.message ?: err::class.java.simpleName)),
            )
        }
    }

    override fun snapshot(): NetworkSnapshot = snapshotRef.get()

    private fun refreshFromActiveNetwork(manager: ConnectivityManager, emitLog: Boolean) {
        val active = runCatching { manager.activeNetwork }.getOrNull()
        val caps = active?.let { runCatching { manager.getNetworkCapabilities(it) }.getOrNull() }
        val hasLan = hasLanCapability(caps)
        val networkKey = "${active?.toString() ?: "none"}:$hasLan"

        val previousKey = lastActiveNetworkKey.getAndSet(networkKey)
        if (previousKey != networkKey) {
            val nextGen = if (previousKey == null) generationCounter.get() else generationCounter.incrementAndGet()
            snapshotRef.set(NetworkSnapshot(generation = nextGen, hasLanTransport = hasLan))
            if (emitLog && previousKey != null) {
                diagnostics.record(
                    level = DiagnosticLevel.INFO,
                    stage = DiagnosticStage.CONNECTION,
                    event = "network.changed",
                    fields = mapOf(
                        "generation" to nextGen.toString(),
                        "hasLanTransport" to hasLan.toString(),
                    ),
                )
            }
        }
    }

    private fun hasLanCapability(caps: NetworkCapabilities?): Boolean {
        if (caps == null) return true
        val hasUsbLan = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            caps.hasTransport(NetworkCapabilities.TRANSPORT_USB)
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI_AWARE) ||
            hasUsbLan
    }
}
