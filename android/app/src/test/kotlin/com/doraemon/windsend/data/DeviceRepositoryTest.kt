package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.relay.RelayKdfCache
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class DeviceRepositoryTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun persistsAndReloadsDevicesAtomicallyAcrossRestarts() = runBlocking {
        val storage = File(tempFolder.root, "devices.json")
        val diagnostics = DiagnosticRecorder()
        val repo = DeviceRepository(storageFile = storage, diagnostics = diagnostics)

        assertTrue(repo.state.value is DeviceStoreState.Loading)
        repo.hydrate()
        assertEquals(DeviceStoreState.Ready(emptyList()), repo.state.awaitSettled())
        assertEquals(emptyList<DeviceProfile>(), repo.currentDevices())

        val added = DeviceProfile(
            id = "dev-1",
            name = "Workstation",
            ip = "192.168.1.20",
            secretKeyHex = "00".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nTEST\n-----END CERTIFICATE-----",
        )
        repo.upsert(added)
        repo.updateById("dev-1") { it.withUpdatedIp("192.168.1.88").copy(unfolded = false) }

        val reloaded = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        reloaded.hydrate()
        val loadedList = reloaded.currentDevices()
        assertEquals(1, loadedList.size)
        assertEquals("192.168.1.88", loadedList.single().ip)
        assertFalse(loadedList.single().unfolded)

        assertTrue(reloaded.delete("dev-1"))
        assertTrue(reloaded.currentDevices().isEmpty())
    }

    @Test
    fun reordersDevicesAndPersistsRelayKdfCacheAcrossRestarts() = runBlocking {
        val storage = File(tempFolder.root, "devices-order.json")
        val diagnostics = DiagnosticRecorder()
        val repo = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        repo.hydrate()

        val d1 = DeviceProfile(
            id = "dev-1",
            name = "Office",
            ip = "10.0.0.1",
            secretKeyHex = "11".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nA\n-----END CERTIFICATE-----",
        )
        val d2 = DeviceProfile(
            id = "dev-2",
            name = "Home",
            ip = "",
            secretKeyHex = "22".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nB\n-----END CERTIFICATE-----",
            enableRelay = true,
            onlyUseRelay = true,
            relayServerAddress = "relay.example.com:6778",
            relaySecretKey = "secret",
            relayKdfSaltB64 = "c2FsdA==",
            relayKdfSecretB64 = "a2Rma2V5",
        )
        val d3 = DeviceProfile(
            id = "dev-3",
            name = "Lab",
            ip = "192.168.5.5",
            secretKeyHex = "33".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nC\n-----END CERTIFICATE-----",
        )
        repo.upsert(d1)
        repo.upsert(d2)
        repo.upsert(d3)

        // Pass partial reorder list: missing devices must still be preserved at the tail.
        val reordered = repo.reorder(listOf("dev-2", "dev-1"))
        assertEquals(listOf("dev-2", "dev-1", "dev-3"), reordered.map { it.id })

        val reloaded = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        reloaded.hydrate()
        assertEquals(listOf("dev-2", "dev-1", "dev-3"), reloaded.currentDevices().map { it.id })
        val home = reloaded.findById("dev-2")!!
        assertTrue(home.isRelayOnly)
        assertEquals("c2FsdA==", home.relayKdfSaltB64)
        assertEquals("a2Rma2V5", home.relayKdfSecretB64)
    }

    @Test
    fun pendingRelayCacheWritesRespectCurrentSettingsAndNewerSalt() = runBlocking {
        val storage = File(tempFolder.root, "relay-cache.json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        val profile = DeviceProfile(
            id = "relay", name = "PC", ip = "", secretKeyHex = "22".repeat(32),
            trustedCertificatePem = "test", relayServerAddress = "relay.example:9999", relaySecretKey = "one",
        )
        val fresh = RelayKdfCache("c2FsdA==", "a2V5")
        val stale = RelayKdfCache("b2xk", "b2xk")
        repo.upsert(profile)
        repo.updateById(profile.id) { it.copy(name = "Renamed") }
        repo.saveRelayKdfCache(profile, fresh)
        repo.saveRelayKdfCache(profile, stale)
        val restored = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        restored.hydrate()
        assertEquals(profile.copy(name = "Renamed").withRelayKdfCache(fresh), restored.findById(profile.id))

        for (changed in listOf(
            profile.withRelayServer("other.example:9999", "one"),
            profile.withRelayServer(profile.relayServerAddress, "two"),
            profile.withRelayServer(profile.relayServerAddress, null),
        )) {
            repo.upsert(changed)
            repo.saveRelayKdfCache(profile, stale)
            assertEquals(changed, repo.findById(profile.id))
        }
        repo.delete(profile.id)
        repo.saveRelayKdfCache(profile, fresh)
        assertTrue(repo.currentDevices().isEmpty())
    }

    @Test
    fun unreadablePairingsRejectMutationsUntilAnExplicitSuccessfulReload() = runBlocking {
        val storage = File(tempFolder.root, "corrupt.json")
        storage.writeText("{not valid json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())

        repo.hydrate()
        assertEquals(DeviceStoreState.Failed, repo.state.awaitSettled())
        val peer = DeviceProfile("id", "Desktop", "127.0.0.1", secretKeyHex = "11".repeat(32), trustedCertificatePem = "test")
        assertTrue(runCatching { repo.upsert(peer) }.isFailure)
        assertEquals("{not valid json", storage.readText())
        storage.writeText("[]")
        repo.hydrate()
        assertEquals(DeviceStoreState.Ready(emptyList()), repo.state.value)
        repo.upsert(peer)
        assertEquals(peer, repo.findById(peer.id))
    }

    @Test
    fun completesAtomicDiskWriteEvenWhenCallerCoroutineCancelsImmediately() = runBlocking {
        val storage = File(tempFolder.root, "non-cancellable-save.json")
        val diagnostics = DiagnosticRecorder()
        val repo = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        repo.hydrate()

        val initial = DeviceProfile(
            id = "dev-save",
            name = "Desk",
            ip = "192.168.1.50",
            secretKeyHex = "ab".repeat(32),
            trustedCertificatePem = "-----BEGIN CERTIFICATE-----\nSAVE\n-----END CERTIFICATE-----",
        )
        val entered = CompletableDeferred<Unit>()
        val job = launch(Dispatchers.Default) {
            repo.upsert(initial)
            entered.complete(Unit)
            repo.updateById("dev-save") { it.copy(enableRelay = true, uploadThreads = 8) }
        }
        entered.await()
        // Immediately cancel the caller as soon as the second mutation begins.
        job.cancel()
        job.join()

        val reloaded = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        reloaded.hydrate()
        val persisted = reloaded.findById("dev-save")
        assertTrue("Persisted device must exist on disk", persisted != null)
        // If updateById ran past memory commit, disk state must match memory state (never truncated/diverged).
        assertEquals(repo.findById("dev-save"), persisted)
    }

    @Test
    fun ignoresUnknownFieldsInPersistedDevicesJson() = runBlocking {
        val storage = File(tempFolder.root, "future-schema.json")
        storage.writeText(
            """[{"id":"dev-1","name":"Desk","ip":"192.168.1.2","secretKeyHex":"${"11".repeat(32)}","trustedCertificatePem":"cert","futureField":true}]""",
        )
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        repo.hydrate()
        assertEquals(listOf("dev-1"), repo.currentDevices().map { it.id })
    }

    @Test
    fun normalMutationRemainsOptimisticAndNonThrowingWhenDiskWriteFails() = runBlocking {
        val storage = File(tempFolder.root, "optimistic.json")
        val diagnostics = DiagnosticRecorder()
        val repo = DeviceRepository(storageFile = storage, diagnostics = diagnostics)
        val initial = DeviceProfile(
            id = "dev-1", name = "Desk", ip = "192.168.1.2",
            secretKeyHex = "11".repeat(32), trustedCertificatePem = "cert",
        )
        repo.upsert(initial)
        tempFolder.newFolder("optimistic.json.tmp")

        val updated = repo.updateById("dev-1") { it.copy(unfolded = false) }
        assertEquals(false, updated?.unfolded)
        assertEquals(false, repo.findById("dev-1")?.unfolded)
        assertTrue(diagnostics.recentEvents().any { it.event == "devices.save.failed" && it.fields.containsKey("error") })
    }

    @Test
    fun restoreCommitsDurablyAndRejectsFailedWritesWithoutPublishing() = runBlocking {
        val storage = File(tempFolder.root, "restore-fail.json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        val original = DeviceProfile(
            id = "dev-1", name = "Office", ip = "192.0.2.1",
            secretKeyHex = "22".repeat(32), trustedCertificatePem = "fixture",
        )
        val replacement = original.copy(id = "dev-2", name = "Home")
        repo.upsert(original)
        val beforeBytes = storage.readBytes()
        tempFolder.newFolder("restore-fail.json.tmp")

        val failed = runCatching {
            repo.restore(DeviceRestoreBase.Reviewed(listOf(original)), listOf(replacement))
        }
        assertTrue(failed.exceptionOrNull() is IOException)
        assertEquals(listOf(original), repo.currentDevices())
        assertTrue(beforeBytes.contentEquals(storage.readBytes()))
    }

    @Test
    fun restoreIgnoresBackgroundRelayKdfCacheChurnWhilePreservingFreshCache() = runBlocking {
        val storage = File(tempFolder.root, "relay-churn.json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        val peer = DeviceProfile(
            id = "dev-1", name = "Office", ip = "",
            secretKeyHex = "22".repeat(32), trustedCertificatePem = "fixture",
            enableRelay = true, onlyUseRelay = true,
            relayServerAddress = "relay.example:6778", relaySecretKey = "secret",
        )
        val added = DeviceProfile(
            id = "dev-2", name = "Home", ip = "192.0.2.2",
            secretKeyHex = "33".repeat(32), trustedCertificatePem = "fixture-2",
        )
        repo.upsert(peer)
        val reviewedSnapshot = repo.currentDevices()
        val freshCache = RelayKdfCache("c2FsdA==", "a2V5")
        repo.saveRelayKdfCache(peer, freshCache)

        repo.restore(DeviceRestoreBase.Reviewed(reviewedSnapshot), listOf(peer, added))
        assertEquals(freshCache, repo.findById("dev-1")?.relayKdfCache)
        assertEquals(added, repo.findById("dev-2"))

        // Even when the reviewed snapshot already held an older KDF cache, carry forward a newer cache.
        val secondSnapshot = repo.currentDevices()
        val newerCache = RelayKdfCache("bmV3c2FsdA==", "bmV3a2V5")
        repo.saveRelayKdfCache(repo.findById("dev-1")!!, newerCache)
        val third = added.copy(id = "dev-3", name = "Lab", ip = "192.0.2.3")
        repo.restore(DeviceRestoreBase.Reviewed(secondSnapshot), secondSnapshot + third)
        assertEquals(newerCache, repo.findById("dev-1")?.relayKdfCache)
        assertEquals(third, repo.findById("dev-3"))

        // Real edits still reject a stale review.
        repo.updateById("dev-2") { it.copy(name = "Edited") }
        val stale = runCatching {
            repo.restore(DeviceRestoreBase.Reviewed(secondSnapshot + third), listOf(peer))
        }
        assertTrue(stale.exceptionOrNull() is DevicesChanged)
    }

    @Test
    fun restoreCanRecoverFromUnreadableStorageAndRejectsReplaceWhenReady() = runBlocking {
        val storage = File(tempFolder.root, "corrupt-restore.json")
        storage.writeText("{not valid json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        repo.hydrate()
        assertEquals(DeviceStoreState.Failed, repo.state.value)

        val recovered = DeviceProfile(
            id = "dev-1", name = "Recovered", ip = "192.0.2.9",
            secretKeyHex = "44".repeat(32), trustedCertificatePem = "fixture",
        )
        repo.restore(DeviceRestoreBase.ReplaceUnreadable, listOf(recovered))
        assertEquals(DeviceStoreState.Ready(listOf(recovered)), repo.state.value)

        val reloaded = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())
        reloaded.hydrate()
        assertEquals(listOf(recovered), reloaded.currentDevices())

        val rejected = runCatching {
            repo.restore(DeviceRestoreBase.ReplaceUnreadable, emptyList())
        }
        assertTrue(rejected.exceptionOrNull() is DevicesChanged)
    }
}
