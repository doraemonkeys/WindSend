package com.doraemon.windsend.backup

import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.data.DevicesChanged
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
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
                localDeviceName = "Pixel 8",
                hasCustomLocalDeviceName = false,
                themePreference = ThemePreference.DARK,
            ),
        )
        val service = BackupService(
            documents = docs,
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = {},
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
            onDevicesRestored = { restoredDevicesCallbackCount++ },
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
    fun restoreReportsPartialCommitWhenDevicesSucceedAndSettingsFail() = runBlocking {
        val deviceStore = FakeDeviceStore(emptyList())
        val settingsStore = FakeSettingsStore(AppUiSettings(), failRestoreWith = IOException("disk full"))
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = {},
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

        val outcome = service.restore(plan)
        assertTrue(outcome is RestoreResult.PartialCommit)
        assertEquals(listOf(cleanPeer), deviceStore.devices)
    }

    @Test
    fun restoreReportsRefreshFailedWhenLocaleOrPostCommitHookFails() = runBlocking {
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
            onDevicesRestored = {},
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val localeOutcome = localeFailureService.restore(plan)
        assertTrue(localeOutcome is RestoreResult.RefreshFailed)

        val callbackFailureService = BackupService(
            documents = FakeDocumentStore(),
            devices = FakeDeviceStore(emptyList()),
            preferences = FakeSettingsStore(AppUiSettings()),
            onDevicesRestored = { throw IllegalStateException("shortcut boom") },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        val callbackOutcome = callbackFailureService.restore(plan)
        assertTrue(callbackOutcome is RestoreResult.RefreshFailed)
    }

    @Test
    fun restoreRethrowsWhenDeviceCommitFailsBeforeAnythingCommits() = runBlocking {
        val deviceStore = FakeDeviceStore(emptyList(), failRestoreWith = DevicesChanged())
        val settingsStore = FakeSettingsStore(AppUiSettings())
        val service = BackupService(
            documents = FakeDocumentStore(),
            devices = deviceStore,
            preferences = settingsStore,
            onDevicesRestored = {},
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
    ) : BackupDeviceStore {
        var restoreCalls = 0

        override suspend fun awaitReadyDevices(): List<DeviceProfile> = devices

        override suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>) {
            restoreCalls++
            failRestoreWith?.let { throw it }
            this.devices = devices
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
