package com.doraemon.windsend.ui.backup

import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupArchive
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.BackupDeviceStore
import com.doraemon.windsend.backup.BackupDocumentStore
import com.doraemon.windsend.backup.BackupService
import com.doraemon.windsend.backup.BackupSettingsStore
import com.doraemon.windsend.backup.RestoreSelection
import com.doraemon.windsend.backup.plan
import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.SettingsRestoreResult
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class BackupSessionTest {
    private val peer = DeviceProfile(
        id = UUID.randomUUID().toString(),
        name = "Workstation",
        ip = "192.168.1.42",
        secretKeyHex = "b2".repeat(32),
        trustedCertificatePem = ca,
    )

    @Test
    fun cancellingSavePickerOrWriteFailurePreservesFormAndSuccessfulExportClearsPassword() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)

        session.updateIncludeSettings(false)
        session.updateExportPassword("strong-pass")
        session.updateExportConfirmation("strong-pass")
        session.prepare(hasExportableDevices = true)

        val saveStep = session.step as BackupStep.Save
        val preparedBytes = saveStep.bytes
        session.save(null)

        assertEquals(BackupStep.Start, session.step)
        assertTrue(preparedBytes.all { it == 0.toByte() })
        assertFalse(session.includeSettings)
        assertEquals("strong-pass", session.exportPassword)
        assertEquals("strong-pass", session.exportConfirmation)

        // Write failure also preserves form and surfaces error with opId.
        docs.failWrite = true
        session.prepare(hasExportableDevices = true)
        assertTrue(session.step is BackupStep.Save)
        session.save("content://backup/fail")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_write_error, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        assertEquals("strong-pass", session.exportPassword)

        // Retry succeeds and clears password fields.
        docs.failWrite = false
        session.prepare(hasExportableDevices = true)
        session.save("content://backup/ok")
        assertEquals(BackupStep.Exported, session.step)
        assertNull(session.error)
        assertEquals("", session.exportPassword)
        assertEquals("", session.exportConfirmation)
    }

    @Test
    fun wrongUnlockPasswordPreservesDraftAndClearsAfterUnlocking() {
        val docs = MemoryDocumentStore()
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        docs.files["content://backup/locked"] = BackupArchive.encode(backup, "correct-pass".toCharArray())
        val session = createSession(docs = docs)

        session.open("content://backup/locked")
        assertTrue(session.step is BackupStep.Unlock)

        session.updateUnlockPassword("correct-pasx")
        session.unlock()
        assertTrue(session.step is BackupStep.Unlock)
        assertEquals(R.string.backup_unlock_error, session.error?.messageRes)
        assertEquals("correct-pasx", session.unlockPassword)

        session.updateUnlockPassword("correct-pass")
        session.unlock()
        assertTrue(session.step is BackupStep.Review)
        assertNull(session.error)
        assertEquals("", session.unlockPassword)
    }

    @Test
    fun interruptedSaveAfterProcessDeathDeletesOrphanDocumentAndReportsError() {
        val docs = MemoryDocumentStore()
        val session = createSession(docs = docs)

        session.save("content://backup/orphan")

        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_export_interrupted, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        assertEquals(listOf("content://backup/orphan"), docs.deleted)
    }

    @Test
    fun partialCommitMapsToRestoredWithPartialFlagAndSettingsFalse() {
        val session = createSession(
            docs = MemoryDocumentStore(),
            settingsError = IOException("prefs write failed"),
        )
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        session.confirm(plan)

        val restored = session.step as BackupStep.Restored
        assertEquals(1, restored.added)
        assertTrue(restored.partialCommit)
        assertFalse(restored.refreshFailed)
        assertFalse(restored.settings)
    }

    private fun createSession(
        docs: MemoryDocumentStore,
        diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
        settingsError: Exception? = null,
    ): BackupSession {
        val service = BackupService(
            documents = docs,
            devices = object : BackupDeviceStore {
                private var stored = listOf(peer)
                override suspend fun awaitReadyDevices(): List<DeviceProfile> = stored
                override suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>) {
                    stored = devices
                }
            },
            preferences = object : BackupSettingsStore {
                private var stored = AppUiSettings(localDeviceName = "Phone")
                override suspend fun awaitCurrentSettings(): AppUiSettings = stored
                override suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult {
                    settingsError?.let { throw it }
                    stored = snapshot.applyTo(stored)
                    return SettingsRestoreResult()
                }
            },
            onDevicesRestored = {},
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        return BackupSession(
            service = service,
            diagnostics = diagnostics,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = Dispatchers.Unconfined,
            cryptoDispatcher = Dispatchers.Unconfined,
        )
    }

    private class MemoryDocumentStore : BackupDocumentStore {
        val files = mutableMapOf<String, ByteArray>()
        val deleted = mutableListOf<String>()
        var failWrite = false

        override fun openInput(uri: String): InputStream =
            ByteArrayInputStream(files[uri] ?: throw IOException("Missing $uri"))

        override fun openOutput(uri: String): OutputStream {
            if (failWrite) throw IOException("Read-only target")
            return object : ByteArrayOutputStream() {
                override fun close() {
                    super.close()
                    files[uri] = toByteArray()
                }
            }
        }

        override fun deleteBestEffort(uri: String) {
            deleted.add(uri)
        }
    }

    companion object {
        private val ca by lazy { TestCertificateAuthority.generateWindSendPair().caPem }
    }
}
