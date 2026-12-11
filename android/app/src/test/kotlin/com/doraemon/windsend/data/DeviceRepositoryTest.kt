package com.doraemon.windsend.data

import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
    fun recoversGracefullyFromCorruptedJsonFile() = runBlocking {
        val storage = File(tempFolder.root, "corrupt.json")
        storage.writeText("{not valid json")
        val repo = DeviceRepository(storageFile = storage, diagnostics = DiagnosticRecorder())

        repo.hydrate()
        assertTrue(repo.state.value is DeviceStoreState.Ready)
        assertTrue(repo.currentDevices().isEmpty())
    }
}
