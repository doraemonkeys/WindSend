package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ConfigurationFileTest {
    @get:Rule val directory = TemporaryFolder()
    private val storage by lazy { File(directory.root, "devices.json") }
    private val peer = DeviceProfile(
        "id", "Office", "192.0.2.1", secretKeyHex = "22".repeat(32), trustedCertificatePem = "fixture",
    )
    private val prefs = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK))

    @Test
    fun upgradesExistingListAndPreservesBothDomainsOnIndependentWrites() = runBlocking {
        storage.writeText(Json.encodeToString(listOf(peer)))
        val file = ConfigurationFile(storage)
        val repo = DeviceRepository(file, DiagnosticRecorder())
        repo.hydrate()
        assertEquals(listOf(peer), repo.currentDevices())
        val devices = listOf(peer.copy(name = "Updated"), peer.copy(id = "other", name = "Home"))
        repo.restore(listOf(peer), devices, prefs)
        assertEquals(Configuration(devices, prefs), ConfigurationFile(storage).read())
        val newer = prefs.copy(localDeviceName = "Mobile")
        file.update { it.copy(settings = newer) }
        repo.delete("id")
        assertEquals(Configuration(listOf(devices.last()), newer), ConfigurationFile(storage).read())
        repo.restore(repo.currentDevices(), devices, null)
        assertEquals(Configuration(devices, newer), ConfigurationFile(storage).read())
    }

    @Test
    fun failedWriteDoesNotPublishDevicesOrSettings() = runBlocking {
        val file = ConfigurationFile(storage)
        val repo = DeviceRepository(file, DiagnosticRecorder())
        repo.upsert(peer)
        val original = storage.readBytes()
        directory.newFolder("devices.json.tmp")
        val result = runCatching { repo.restore(listOf(peer), emptyList(), prefs) }
        assertTrue(result.exceptionOrNull() is IOException)
        assertEquals(listOf(peer), repo.currentDevices())
        assertNull(file.read().settings)
        assertTrue(original.contentEquals(storage.readBytes()))
        assertEquals(Configuration(listOf(peer)), ConfigurationFile(storage).read())
    }

    @Test
    fun stalePreviewNeverOverwritesALaterDeviceEdit() = runBlocking {
        val repo = DeviceRepository(storage, DiagnosticRecorder())
        repo.upsert(peer)
        val result = runCatching { repo.restore(emptyList(), emptyList(), prefs) }
        assertTrue(result.exceptionOrNull() is DevicesChanged)
        assertEquals(Configuration(listOf(peer)), ConfigurationFile(storage).read())
    }
}
