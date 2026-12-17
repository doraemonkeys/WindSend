package com.doraemon.windsend.backup

import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.DevicesChanged
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.PullSyncTarget
import com.doraemon.windsend.runtime.SettingsRestoreResult
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class BackupServiceTest {
    private val peer = DeviceProfile(
        id = UUID.randomUUID().toString(),
        name = "Desktop",
        ip = "192.168.1.20",
        secretKeyHex = "a1".repeat(32),
        trustedCertificatePem = ca,
        enableRelay = true,
        relayServerAddress = "relay.example:6778",
        relaySecretKey = "relay-pass",
        relayKdfSaltB64 = "c2FsdA==",
        relayKdfSecretB64 = "a2V5",
    )

    @Test
    fun prepareWriteAndReadRoundTripStripsRelayCacheAndRespectsCustomName() = runBlocking {
        val docs = FakeDocumentStore()
        val deviceStore = FakeDeviceStore(listOf(peer))
        val settingsStore = FakeSettingsStore(
            AppUiSettings(
                defaultLocalDeviceName = "Pixel 8",
                themePreference = ThemePreference.DARK,
                pullSyncTarget = PullSyncTarget.FirstDevice,
            ),
        )
        val service = BackupService(
            documents = docs,
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = { _, _ -> },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
            nowMillis = { 123456L },
        )

        val encoded = service.prepare(includeDevices = true, includeSettings = true, password = null)
        service.write("content://backup/1", encoded)
        val archive = service.read("content://backup/1") as BackupArchive.Plain

        assertEquals(123456L, archive.contents.createdAtMillis)
        assertEquals("Pixel 8", archive.contents.source)
        assertEquals("0.9.5", archive.contents.appVersion)
        assertNull(archive.contents.devices.single().relayKdfSaltB64)
        assertNull(archive.contents.devices.single().relayKdfSecretB64)
        assertNull(archive.contents.settings?.localDeviceName)
        assertEquals(ThemePreference.DARK, archive.contents.settings?.theme)
        assertEquals(PullSyncTarget.FirstDevice, archive.contents.settings?.pullTarget)

        // Settings-only backups omit pullSyncTarget so restoring them never wipes local sync routing.
        val settingsOnlyBytes = service.prepare(includeDevices = false, includeSettings = true, password = null)
        service.write("content://backup/settings-only", settingsOnlyBytes)
        val settingsOnly = service.read("content://backup/settings-only") as BackupArchive.Plain
        assertTrue(settingsOnly.contents.devices.isEmpty())
        assertNull(settingsOnly.contents.settings?.pullTarget)
    }

    @Test
    fun settingsOnlyRestoreSkipsDeviceStoreAndPostDeviceCallback() = runBlocking {
        val deviceStore = FakeDeviceStore(listOf(peer), failRestoreWith = DevicesChanged())
        val settingsStore = FakeSettingsStore(AppUiSettings())
        var restoredDevicesCallbackCount = 0
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = { _, _ -> restoredDevicesCallbackCount++ },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val backup = BackupContents(
            createdAtMillis = 1L,
            source = "Phone",
            appVersion = "0.9.5",
            devices = listOf(peer.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(listOf(peer), RestoreSelection(emptySet(), includeSettings = true))

        val outcome = service.restore(plan)
        assertEquals(RestoreResult.Applied, outcome)
        assertEquals(0, deviceStore.restoreCalls)
        assertEquals(1, settingsStore.restoreCalls)
        assertEquals(0, restoredDevicesCallbackCount)
    }

    @Test
    fun restoreReportsPartialCommitAndStillRefreshesCommittedDevicesWhenSettingsFail() = runBlocking {
        val deviceStore = FakeDeviceStore(emptyList())
        val settingsStore = FakeSettingsStore(AppUiSettings(), failRestoreWith = IOException("disk full"))
        var deviceCallbackCalls = 0
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = { _, _ -> deviceCallbackCalls++ },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val cleanPeer = peer.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)
        val backup = BackupContents(
            createdAtMillis = 1L,
            source = "Phone",
            appVersion = "0.9.5",
            devices = listOf(cleanPeer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        val outcome = service.restore(plan) as RestoreResult.PartialCommit
        assertTrue(outcome.cause is IOException)
        assertEquals(1, deviceCallbackCalls)
        assertEquals(listOf(cleanPeer), deviceStore.devices)

        // A throwing best-effort device hook must neither skip settings restore nor mask its failure.
        val settingsStoreAfterHookFailure = FakeSettingsStore(AppUiSettings(), failRestoreWith = IOException("disk full"))
        val failingHookService = BackupService(
            documents = FakeDocumentStore(),
            devices = FakeDeviceStore(emptyList()),
            preferences = settingsStoreAfterHookFailure,
            onDevicesRestored = { _, _ -> throw IllegalStateException("hook boom") },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val hookAndSettingsFailed = failingHookService.restore(plan) as RestoreResult.PartialCommit
        assertEquals(1, settingsStoreAfterHookFailure.restoreCalls)
        assertTrue(hookAndSettingsFailed.cause is IOException)
    }

    @Test
    fun restoreReportsRefreshFailedWhenLocaleFailsAndIsolatesBestEffortDeviceHook() = runBlocking {
        val cleanPeer = peer.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)
        val backup = BackupContents(
            createdAtMillis = 1L,
            source = "Phone",
            appVersion = "0.9.5",
            devices = listOf(cleanPeer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(DeviceStoreState.Failed, RestoreSelection(backup))

        val localeFailureService = BackupService(
            documents = FakeDocumentStore(),
            devices = FakeDeviceStore(emptyList()),
            preferences = FakeSettingsStore(
                AppUiSettings(),
                restoreResult = SettingsRestoreResult(localeRefreshError = SecurityException("locale blocked")),
            ),
            onDevicesRestored = { _, _ -> },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val localeOutcome = localeFailureService.restore(plan) as RestoreResult.RefreshFailed
        assertTrue(localeOutcome.localeRefreshError is SecurityException)

        // Post-commit device hooks are best-effort: failures must not abort settings restore or
        // fabricate a RefreshFailed / PartialCommit result.
        val settingsAfterHookFailure = FakeSettingsStore(AppUiSettings())
        val callbackFailureService = BackupService(
            documents = FakeDocumentStore(),
            devices = FakeDeviceStore(emptyList()),
            preferences = settingsAfterHookFailure,
            onDevicesRestored = { _, _ -> throw IllegalStateException("hook boom") },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        assertEquals(RestoreResult.Applied, callbackFailureService.restore(plan))
        assertEquals(1, settingsAfterHookFailure.restoreCalls)

        val devicesOnlyPlan = backup.plan(emptyList(), RestoreSelection(setOf(cleanPeer.id), includeSettings = false))
        assertEquals(RestoreResult.Applied, callbackFailureService.restore(devicesOnlyPlan))
    }

    @Test
    fun restorePassesCommittedProfilesIncludingCarriedForwardCachesToPostCommitHook() = runBlocking {
        val cleanPeer = peer.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)
        val deviceStore = FakeDeviceStore(
            devices = listOf(peer),
            onRestore = { incoming -> incoming.map { it.copy(relayKdfSaltB64 = peer.relayKdfSaltB64, relayKdfSecretB64 = peer.relayKdfSecretB64) } },
        )
        var capturedUpdated: List<DeviceProfile> = emptyList()
        var capturedAll: List<DeviceProfile> = emptyList()
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = FakeSettingsStore(AppUiSettings()),
            onDevicesRestored = { updated, all ->
                capturedUpdated = updated
                capturedAll = all
            },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val backup = BackupContents(
            createdAtMillis = 1L,
            source = "Phone",
            appVersion = "0.9.5",
            devices = listOf(cleanPeer.copy(name = "Desktop Renamed")),
            settings = null,
        )
        val plan = backup.plan(
            listOf(peer),
            RestoreSelection(setOf(cleanPeer.id), includeSettings = false, conflicts = ConflictPolicy.UPDATE),
        )

        assertEquals(RestoreResult.Applied, service.restore(plan))
        assertEquals(peer.relayKdfCache, capturedUpdated.single().relayKdfCache)
        assertEquals(capturedUpdated, capturedAll)
    }

    @Test
    fun restoreRethrowsWhenCommitFailsBeforeAnythingCommits() = runBlocking {
        val deviceStore = FakeDeviceStore(emptyList(), failRestoreWith = DevicesChanged())
        val settingsStore = FakeSettingsStore(AppUiSettings())
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = { _, _ -> },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val cleanPeer = peer.copy(relayKdfSaltB64 = null, relayKdfSecretB64 = null)
        val backup = BackupContents(
            createdAtMillis = 1L,
            source = "Phone",
            appVersion = "0.9.5",
            devices = listOf(cleanPeer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        val failure = runCatching { service.restore(plan) }.exceptionOrNull()
        assertTrue(failure is DevicesChanged)
        assertEquals(0, settingsStore.restoreCalls)

        val settingsOnlyService = BackupService(
            documents = FakeDocumentStore(),
            devices = FakeDeviceStore(emptyList()),
            preferences = FakeSettingsStore(AppUiSettings(), failRestoreWith = IOException("prefs write failed")),
            onDevicesRestored = { _, _ -> },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val settingsOnlyPlan = backup.plan(emptyList(), RestoreSelection(emptySet(), includeSettings = true))
        val settingsFailure = runCatching { settingsOnlyService.restore(settingsOnlyPlan) }.exceptionOrNull()
        assertTrue(settingsFailure is IOException)
    }

    @Test
    fun contentSchemeGuardAcceptsContentAndRejectsOtherSchemesWithSecurityException() {
        AndroidBackupDocumentStore.ensureContentScheme("content")
        for (rejected in listOf("file", "CONTENT", "android.resource", "", null)) {
            val failure = runCatching { AndroidBackupDocumentStore.ensureContentScheme(rejected) }.exceptionOrNull()
            assertTrue("Expected SecurityException for scheme=$rejected, got $failure", failure is SecurityException)
            assertEquals("Unsupported backup URI scheme", failure?.message)
        }
    }

    private class FakeDocumentStore : BackupDocumentStore {
        val files = mutableMapOf<String, ByteArray>()
        val deleted = mutableListOf<String>()

        override fun openInput(uri: String): InputStream =
            ByteArrayInputStream(files[uri] ?: throw IOException("Missing $uri"))

        override fun openOutput(uri: String): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                files[uri] = toByteArray()
            }
        }

        override fun deleteBestEffort(uri: String) {
            deleted.add(uri)
            files.remove(uri)
        }
    }

    private class FakeDeviceStore(
        var devices: List<DeviceProfile>,
        private val failRestoreWith: Exception? = null,
        private val onRestore: (List<DeviceProfile>) -> List<DeviceProfile> = { it },
    ) : BackupDeviceStore {
        var restoreCalls = 0

        override suspend fun awaitReadyDevices(): List<DeviceProfile> = devices

        override suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>): List<DeviceProfile> {
            restoreCalls++
            failRestoreWith?.let { throw it }
            this.devices = onRestore(devices)
            return this.devices
        }
    }

    private class FakeSettingsStore(
        private var current: AppUiSettings,
        private val failRestoreWith: Exception? = null,
        private val restoreResult: SettingsRestoreResult = SettingsRestoreResult(),
    ) : BackupSettingsStore {
        var restoreCalls = 0

        override suspend fun awaitCurrentSettings(): AppUiSettings = current

        override suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult {
            restoreCalls++
            failRestoreWith?.let { throw it }
            current = snapshot.applyTo(current)
            return restoreResult
        }
    }

    companion object {
        private val ca by lazy { TestCertificateAuthority.generateWindSendPair().caPem }
    }
}
