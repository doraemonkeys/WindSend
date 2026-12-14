package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceActionExecutor
import com.doraemon.windsend.protocol.device.DeviceEndpoint
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.device.DeviceProfileStore
import com.doraemon.windsend.protocol.device.DeviceRuntimeRegistry
import com.doraemon.windsend.protocol.device.NetworkEnvironmentProvider
import com.doraemon.windsend.protocol.device.NetworkSnapshot
import com.doraemon.windsend.protocol.device.VerifiedLanEndpoint
import com.doraemon.windsend.protocol.discovery.DeviceDiscoveryService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RediscoveryCommitTest {
    @get:Rule val directory = TemporaryFolder()
    private val diagnostics = DiagnosticRecorder()
    private val file by lazy { File(directory.root, "devices.json") }
    private val repo by lazy { DeviceRepository(file, diagnostics) }
    private val registry = DeviceRuntimeRegistry()
    private val source = DeviceProfile(
        id = "pc", name = "Desktop", ip = "192.168.1.2", secretKeyHex = "key", trustedCertificatePem = "cert",
    )
    private val old = VerifiedLanEndpoint(DeviceEndpoint("192.168.1.10"), 1L)
    private val fresh = VerifiedLanEndpoint(DeviceEndpoint("192.168.2.20"), 2L)
    private var network = NetworkSnapshot(1L)

    private fun executor(
        store: DeviceProfileStore = repo,
        scan: suspend () -> VerifiedLanEndpoint,
    ): DeviceActionExecutor {
        val discovery = object : DeviceDiscoveryService {
            override suspend fun discover(localDeviceName: String, port: Int, probeTimeoutMs: Int) = error("unused")
            override suspend fun pairAt(endpoint: DeviceEndpoint, localDeviceName: String, timeoutMs: Int) = error("unused")
            override suspend fun findServer(profile: DeviceProfile, localDeviceName: String, probeTimeoutMs: Int) = scan()
        }
        return DeviceActionExecutor(discovery, registry, diagnostics, store, NetworkEnvironmentProvider { network })
    }

    @Test
    fun networkChangesWhileOldResultWaitsForTheRepository() = runBlocking {
        repo.upsert(source)
        val release = CompletableDeferred<Unit>()
        val store = object : DeviceProfileStore by repo {
            override suspend fun updateById(deviceId: String, transform: (DeviceProfile) -> DeviceProfile?): DeviceProfile? {
                if (network.generation == 1L) release.await()
                return repo.updateById(deviceId, transform)
            }
        }
        val executor = executor(store) { if (network.generation == 1L) old else fresh }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.tryBackgroundRediscovery(source, "phone") }
        network = NetworkSnapshot(2L)
        assertEquals(fresh, executor.tryBackgroundRediscovery(source, "phone"))
        release.complete(Unit)
        assertNull(pending.await())
        val reloaded = DeviceRepository(file, diagnostics)
        reloaded.hydrate()
        assertEquals(fresh.endpoint, reloaded.findById(source.id)?.directEndpointOrNull)
    }

    @Test
    fun losingLanOrMovingAfterVerificationDoesNotSaveOrRetry() = runBlocking {
        repo.upsert(source)
        for (next in listOf(NetworkSnapshot(1L, hasLanTransport = false), NetworkSnapshot(2L))) {
            network = NetworkSnapshot(1L)
            val executor = executor {
                network = next
                old
            }
            var attempts = 0
            val timeout = ProtocolException.Timeout("cached IP")
            val error = runCatching {
                executor.execute(source.id, "copy", "phone") {
                    attempts++
                    throw timeout
                }
            }.exceptionOrNull()
            assertEquals(timeout, error)
            assertEquals(1, attempts)
            assertEquals(source, repo.findById(source.id))
        }
    }

    @Test
    fun movingDuringDiskPersistencePreventsRetryOnTheNextLan() = runBlocking {
        repo.upsert(source)
        val store = object : DeviceProfileStore by repo {
            override suspend fun updateById(deviceId: String, transform: (DeviceProfile) -> DeviceProfile?): DeviceProfile? {
                val saved = repo.updateById(deviceId, transform)
                network = NetworkSnapshot(2L)
                return saved
            }
        }
        val executor = executor(store) { old }
        var attempts = 0
        val timeout = ProtocolException.Timeout("cached IP")
        val error = runCatching {
            executor.execute(source.id, "copy", "phone") {
                attempts++
                throw timeout
            }
        }.exceptionOrNull()
        assertEquals(timeout, error)
        assertEquals(1, attempts)
        assertEquals(old.endpoint, repo.findById(source.id)?.directEndpointOrNull)
    }

    @Test
    fun newScanWinsEvenIfItReconfirmsTheSavedIpAndBothProbesUsedTheNewLan() = runBlocking {
        repo.upsert(source)
        val release = CompletableDeferred<Unit>()
        val unchanged = VerifiedLanEndpoint(DeviceEndpoint(source.ip), 2L)
        val executor = executor {
            if (network.generation == 1L) {
                release.await()
                fresh
            } else unchanged
        }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { executor.tryBackgroundRediscovery(source, "phone") }
        network = NetworkSnapshot(2L)
        assertEquals(unchanged, executor.tryBackgroundRediscovery(source, "phone"))
        val state = registry.stateFor(source.id)
        state.recordDirectFailure(DiagnosticErrorKind.TIMEOUT, 100, 2)
        state.recordRelaySuccess(101, 2)
        release.complete(Unit)
        assertNull(pending.await())
        assertEquals(source, repo.findById(source.id))
        assertTrue(state.shouldPreferRelayFirst(102, 2))
    }

    @Test
    fun backgroundLeaderAndForegroundFollowerShareVerificationOnTheNewLan() = runBlocking {
        repo.upsert(source)
        val release = CompletableDeferred<Unit>()
        var scans = 0
        val executor = executor {
            scans++
            release.await()
            fresh
        }
        val prewarm = async(start = CoroutineStart.UNDISPATCHED) { executor.tryBackgroundRediscovery(source, "phone") }
        val foreground = async(start = CoroutineStart.UNDISPATCHED) {
            executor.execute(source.id, "copy", "phone") {
                if (it.ip == source.ip) throw ProtocolException.Timeout("cached IP")
                it.ip
            }
        }
        network = NetworkSnapshot(2L)
        val state = registry.stateFor(source.id)
        state.recordDirectFailure(DiagnosticErrorKind.TIMEOUT, 100, 2)
        state.recordRelaySuccess(101, 2)
        release.complete(Unit)
        assertEquals(fresh, prewarm.await())
        assertEquals(fresh.endpoint.host, foreground.await())
        assertEquals(1, scans)
        assertFalse(state.shouldPreferRelayFirst(102, 2))
    }

    @Test
    fun discoveryRespectsManualEditsPairingChangesAndDeletion() = runBlocking {
        val executor = executor { old }
        for (edited in listOf(
            source.copy(ip = "192.168.1.9"),
            source.copy(autoSelect = false),
            source.copy(port = 8080),
            source.copy(secretKeyHex = "repaired"),
            source.copy(trustedCertificatePem = "replaced"),
            source.copy(enableRelay = true, onlyUseRelay = true, relayServerAddress = "relay.example:1234"),
        )) {
            repo.upsert(edited)
            assertNull(executor.tryBackgroundRediscovery(source, "phone"))
            assertEquals(edited, repo.findById(source.id))
        }
        repo.delete(source.id)
        assertNull(executor.tryBackgroundRediscovery(source, "phone"))
        assertNull(repo.findById(source.id))
    }

    @Test
    fun temporaryDirectAccessForRelaySetupSurvivesRediscoveryWithoutChangingSettings() = runBlocking {
        val forced = source.copy(enableRelay = true, onlyUseRelay = true, relayServerAddress = "relay.example:1234")
        repo.upsert(forced)
        val executor = executor { old }
        val retried = executor.execute(
            forced.id, "setRelayServer", "phone", profileForAction = { it.copy(onlyUseRelay = false) },
        ) {
            assertFalse(it.onlyUseRelay)
            if (it.ip == forced.ip) throw ProtocolException.Timeout("cached IP")
            it.ip
        }
        assertEquals(old.endpoint.host, retried)
        assertEquals(forced.withUpdatedIp(retried), repo.findById(forced.id))
    }
}
