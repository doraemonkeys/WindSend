package com.doraemon.windsend.ui.backup

import com.doraemon.windsend.R
import com.doraemon.windsend.backup.AndroidBackupDocumentStore
import com.doraemon.windsend.backup.BackupArchive
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.BackupDeviceStore
import com.doraemon.windsend.backup.BackupDocumentStore
import com.doraemon.windsend.backup.BackupService
import com.doraemon.windsend.backup.BackupSettingsStore
import com.doraemon.windsend.backup.RestoreSelection
import com.doraemon.windsend.backup.plan
import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DevicesChanged
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.protocol.crypto.AesGcmCipher
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.SettingsRestoreResult
import com.doraemon.windsend.ui.theme.ThemePreference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.CoroutineContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Base64
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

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
        assertTrue(session.consumeSavePickerLaunch(saveStep))
        assertFalse(session.consumeSavePickerLaunch(saveStep))
        val preparedBytes = saveStep.bytes
        val prepareOpId = diagnostics.recentEvents().last { it.event == "backup.export.prepare.started" }.opId
        session.save(null)

        assertEquals(BackupStep.Start, session.step)
        assertTrue(preparedBytes.all { it == 0.toByte() })
        assertFalse(session.includeSettings)
        assertEquals("strong-pass", session.exportPassword)
        assertEquals("strong-pass", session.exportConfirmation)
        val cancelEvent = diagnostics.recentEvents().last { it.event == "backup.export.write.cancelled" }
        assertEquals(prepareOpId, cancelEvent.opId)
        assertEquals("picker", cancelEvent.fields["reason"])

        // Write failure cleans up the empty document, preserves form, and surfaces error with opId.
        docs.failWrite = true
        session.prepare(hasExportableDevices = true)
        assertTrue(session.step is BackupStep.Save)
        session.save("content://backup/fail")
        assertEquals(BackupStep.Start, session.step)
        assertNull(session.notice)
        assertEquals(R.string.backup_write_error, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        assertEquals(listOf("content://backup/fail"), docs.deleted)
        assertEquals("strong-pass", session.exportPassword)

        // Retry succeeds, sets Exported notice, and clears password fields.
        docs.failWrite = false
        session.prepare(hasExportableDevices = true)
        session.save("content://backup/ok")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(BackupNotice.Exported, session.notice)
        assertNull(session.error)
        assertEquals("", session.exportPassword)
        assertEquals("", session.exportConfirmation)

        // Opening an invalid archive clears the stale Exported notice and logs the structured reason.
        docs.files["content://backup/bad"] = """{"format":"OtherApp","version":1}""".encodeToByteArray()
        session.open("content://backup/bad")
        assertEquals(BackupStep.Start, session.step)
        assertNull(session.notice)
        assertEquals(R.string.backup_invalid, session.error?.messageRes)
        assertTrue(
            diagnostics.recentEvents().any {
                it.event == "backup.restore.read.failed" &&
                    it.fields["errorType"] == "InvalidBackup" &&
                    it.fields["reason"] == "envelope.format"
            },
        )
        // Opening a non-UTF-8 binary file reports invalid backup rather than a storage read error.
        docs.files["content://backup/binary"] = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00, 0x01)
        session.open("content://backup/binary")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_invalid, session.error?.messageRes)
        assertTrue(
            diagnostics.recentEvents().any {
                it.event == "backup.restore.read.failed" &&
                    it.fields["errorType"] == "InvalidBackup" &&
                    it.fields["reason"] == "envelope.utf8"
            },
        )
        // Opening a syntactically broken JSON file logs a structured envelope.json reason.
        docs.files["content://backup/broken-json"] = "{broken".encodeToByteArray()
        session.open("content://backup/broken-json")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_invalid, session.error?.messageRes)
        assertTrue(
            diagnostics.recentEvents().any {
                it.event == "backup.restore.read.failed" &&
                    it.fields["errorType"] == "InvalidBackup" &&
                    it.fields["reason"] == "envelope.json"
            },
        )
        // Opening a future-version backup with new fields reports unsupported version, not damaged file.
        docs.files["content://backup/v2"] =
            """{"format":"WindSend.Android","version":2,"kdf":"argon2id"}""".encodeToByteArray()
        session.open("content://backup/v2")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_version_error, session.error?.messageRes)
        assertTrue(
            diagnostics.recentEvents().any {
                it.event == "backup.restore.read.failed" &&
                    it.fields["errorType"] == "UnsupportedBackup"
            },
        )
    }

    @Test
    fun nonContentUriAndStreamFailuresMapToStorageErrorsRatherThanInvalidBackup() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)

        // Fallback pickers returning file:// must report a read error, never "invalid or damaged backup".
        val fileUri = "file:///storage/emulated/0/Download/WindSend-secret.json"
        session.open(fileUri)
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_read_error, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        val securityReadEvent = diagnostics.recentEvents().last { it.event == "backup.restore.read.failed" }
        assertEquals("SecurityException", securityReadEvent.fields["errorType"])
        assertNull(securityReadEvent.fields["reason"])
        assertTrue(securityReadEvent.fields.values.none { "WindSend-secret" in it || "file://" in it })

        // Missing or unreadable content:// streams also map to backup_read_error.
        session.open("content://backup/missing")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_read_error, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        val ioReadEvent = diagnostics.recentEvents().last { it.event == "backup.restore.read.failed" }
        assertEquals("IOException", ioReadEvent.fields["errorType"])

        // Rejecting a non-content:// save target scrubs pending bytes and reports backup_write_error.
        session.updateEncrypt(false)
        session.prepare(hasExportableDevices = true)
        val pendingBytes = (session.step as BackupStep.Save).bytes
        session.save(fileUri)
        assertEquals(BackupStep.Start, session.step)
        assertTrue(pendingBytes.all { it == 0.toByte() })
        assertEquals(R.string.backup_write_error, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        val writeEvent = diagnostics.recentEvents().last { it.event == "backup.export.write.failed" }
        assertEquals("SecurityException", writeEvent.fields["errorType"])
    }

    @Test
    fun busySaveStepIgnoresReEntryAndCloseKeepsNoticeWhileWipingSecrets() {
        val docs = MemoryDocumentStore()
        val session = createSession(docs = docs)

        session.updateExportPassword("secret-pass")
        session.updateExportConfirmation("secret-pass")
        session.prepare(hasExportableDevices = true)
        val saveStep = session.step as BackupStep.Save

        // Re-entering prepare/open while waiting on CreateDocument must not clobber the pending Save.
        docs.files["content://backup/other"] = """{"format":"OtherApp","version":1}""".encodeToByteArray()
        session.prepare(hasExportableDevices = true)
        session.open("content://backup/other")
        assertTrue(session.step === saveStep)

        session.save("content://backup/saved")
        assertEquals(BackupNotice.Exported, session.notice)
        session.close()
        assertEquals(BackupStep.Start, session.step)
        assertEquals(BackupNotice.Exported, session.notice)

        // Closing while holding unsaved bytes and draft passwords scrubs both immediately.
        val unsavedSession = createSession(docs = docs)
        unsavedSession.updateExportPassword("draft-pass")
        unsavedSession.updateExportConfirmation("draft-pass")
        unsavedSession.prepare(hasExportableDevices = true)
        val pendingBytes = (unsavedSession.step as BackupStep.Save).bytes
        unsavedSession.close()
        assertTrue(pendingBytes.all { it == 0.toByte() })
        assertEquals("", unsavedSession.exportPassword)
        assertEquals("", unsavedSession.exportConfirmation)
        assertEquals(BackupStep.Start, unsavedSession.step)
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
    fun terminalUnlockFailuresReturnToStartClearPasswordAndPreserveExportDraft() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)
        val password = "right-pass".toCharArray()
        val salt = ByteArray(16) { (it + 1).toByte() }
        val spec = PBEKeySpec(password, salt, 600_000, 256)
        val cipher = try {
            AesGcmCipher(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded)
        } finally {
            spec.clearPassword()
        }
        val aad = "WindSend.Android/1".encodeToByteArray()
        val encoder = Base64.getEncoder()

        fun encodeLockedPayload(raw: ByteArray): ByteArray {
            val packet = cipher.encrypt(raw, aad)
            return """{"format":"WindSend.Android","version":1,"encrypted":{"salt":"${encoder.encodeToString(salt)}","packet":"${encoder.encodeToString(packet)}"}}"""
                .encodeToByteArray()
        }

        // Preserve unrelated export draft state across a terminal unlock failure.
        session.updateIncludeSettings(false)
        session.updateExportPassword("keep-export-pass")
        session.updateExportConfirmation("keep-export-pass")

        // 1. Valid AES-GCM decryption yielding corrupt JSON (InvalidBackup) returns to Start.
        docs.files["content://backup/corrupt-payload"] = encodeLockedPayload("""{"broken":true""".encodeToByteArray())
        session.open("content://backup/corrupt-payload")
        val corruptOpId = (session.step as BackupStep.Unlock).opId

        session.updateUnlockPassword("right-pass")
        session.unlock()

        assertEquals(BackupStep.Start, session.step)
        assertEquals("", session.unlockPassword)
        assertEquals(R.string.backup_invalid, session.error?.messageRes)
        assertEquals(corruptOpId, session.error?.opId)
        val corruptEvent = diagnostics.recentEvents().last { it.event == "backup.restore.unlock.failed" }
        assertEquals(corruptOpId, corruptEvent.opId)
        assertEquals("InvalidBackup", corruptEvent.fields["errorType"])
        assertEquals("payload.json", corruptEvent.fields["reason"])
        assertFalse(session.includeSettings)
        assertEquals("keep-export-pass", session.exportPassword)
        assertEquals("keep-export-pass", session.exportConfirmation)
        session.dismissError()

        // Returning to Start stops associating subsequent picker failures with the failed unlock opId.
        session.pickerFailed(IOException("picker unavailable"))
        assertNotEquals(corruptOpId, session.error?.opId)
        session.dismissError()

        // 2. Valid AES-GCM decryption exceeding device limit (BackupTooLarge) also returns to Start.
        val singleDeviceJson = Json.parseToJsonElement(
            BackupArchive.encode(
                BackupContents(10L, "Old Phone", "0.9.5", listOf(peer), settings = null),
                null,
            ).decodeToString(),
        ).jsonObject.getValue("plain").jsonObject.getValue("devices").jsonArray.single().toString()
        val oversizedPayload = buildString {
            append("""{"createdAtMillis":10,"source":"Old Phone","appVersion":"0.9.5","devices":[""")
            repeat(513) { index ->
                if (index > 0) append(',')
                append(singleDeviceJson)
            }
            append("""],"settings":null}""")
        }
        docs.files["content://backup/too-many-devices"] = encodeLockedPayload(oversizedPayload.encodeToByteArray())
        session.open("content://backup/too-many-devices")
        val tooLargeOpId = (session.step as BackupStep.Unlock).opId

        session.updateUnlockPassword("right-pass")
        session.unlock()

        assertEquals(BackupStep.Start, session.step)
        assertEquals("", session.unlockPassword)
        assertEquals(R.string.backup_too_large, session.error?.messageRes)
        assertEquals(tooLargeOpId, session.error?.opId)
        val tooLargeEvent = diagnostics.recentEvents().last { it.event == "backup.restore.unlock.failed" }
        assertEquals(tooLargeOpId, tooLargeEvent.opId)
        assertEquals("BackupTooLarge", tooLargeEvent.fields["errorType"])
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
    fun appliedRestoreMapsToNonWarningNoticeWithoutOpId() {
        val session = createSession(docs = MemoryDocumentStore())
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        session.confirm(plan)

        assertEquals(BackupStep.Start, session.step)
        val restored = session.notice as BackupNotice.Restored
        assertEquals(1, restored.added)
        assertNull(restored.warning)
        assertFalse(restored.isWarning)
        assertTrue(restored.settingsRestored)
        assertNull(restored.opId)
    }

    @Test
    fun partialCommitMapsToNoticeWithOpIdAndClearsOnFormEdit() {
        val diagnostics = DiagnosticRecorder()
        val session = createSession(
            docs = MemoryDocumentStore(),
            diagnostics = diagnostics,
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

        assertEquals(BackupStep.Start, session.step)
        val restored = session.notice as BackupNotice.Restored
        assertEquals(1, restored.added)
        assertEquals(RestoreWarning.PARTIAL_COMMIT, restored.warning)
        assertTrue(restored.isWarning)
        assertFalse(restored.settingsRestored)
        assertNotNull(restored.opId)
        assertTrue(
            diagnostics.recentEvents().any {
                it.event == "backup.restore.partial_commit" &&
                    it.opId == restored.opId &&
                    it.fields["errorType"] == "IOException"
            },
        )

        // Editing the export form clears any previous completion banner.
        session.updateIncludeSettings(false)
        assertNull(session.notice)
    }

    @Test
    fun localeRefreshFailureLogsLocaleTargetWithNoticeOpId() {
        val diagnostics = DiagnosticRecorder()
        val session = createSession(
            docs = MemoryDocumentStore(),
            diagnostics = diagnostics,
            localeRefreshError = SecurityException("locale blocked"),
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

        val restored = session.notice as BackupNotice.Restored
        assertEquals(RestoreWarning.LOCALE_REFRESH_FAILED, restored.warning)
        assertTrue(restored.isWarning)
        assertTrue(restored.settingsRestored)
        assertNotNull(restored.opId)
        val refreshEvents = diagnostics.recentEvents().filter { it.event == "backup.restore.refresh.failed" }
        assertEquals(1, refreshEvents.size)
        assertEquals("locale", refreshEvents.single().fields["target"])
        assertEquals("SecurityException", refreshEvents.single().fields["errorType"])
        assertEquals(restored.opId, refreshEvents.single().opId)
    }

    @Test
    fun closedSessionIgnoresActionsDraftEditsAndPickerDiagnostics() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        session.updateExportPassword("secret-pass")
        session.updateExportConfirmation("secret-pass")
        session.prepare(hasExportableDevices = true)
        session.save("content://backup/exported")
        assertEquals(BackupNotice.Exported, session.notice)

        session.close()
        val eventsAfterClose = diagnostics.recentEvents().size
        docs.files["content://backup/other"] = BackupArchive.encode(backup, null)

        session.prepare(hasExportableDevices = true)
        session.open("content://backup/other")
        session.save("content://backup/orphan")
        session.cancelSave()
        session.setRouteForeground(false)
        session.unlock()
        session.confirm(plan)
        session.pickerFallback("android.intent.action.GET_CONTENT", IOException("unavailable"))
        session.pickerFailed(IOException("picker failed"))
        session.updateIncludeDevices(false)
        session.updateIncludeSettings(false)
        session.updateEncrypt(false)
        session.updateExportPassword("should-not-store")
        session.updateExportConfirmation("should-not-store")
        session.updateUnlockPassword("should-not-store")
        session.reset()
        session.dismissError()

        assertFalse(session.consumeSavePickerLaunch(BackupStep.Save(byteArrayOf(1), "closed-op")))
        assertEquals(BackupStep.Start, session.step)
        assertEquals(BackupNotice.Exported, session.notice)
        assertNull(session.progress)
        assertNull(session.error)
        assertTrue(session.includeSettings)
        assertTrue(session.encrypt)
        assertTrue(session.isIncludeDevicesSelected(hasExportableDevices = true))
        assertEquals("", session.exportPassword)
        assertEquals("", session.exportConfirmation)
        assertEquals("", session.unlockPassword)
        assertTrue(docs.deleted.isEmpty())
        assertEquals(eventsAfterClose, diagnostics.recentEvents().size)
    }

    @Test
    fun closingDuringInFlightStepCancelsWorkAndRecordsCancelledDiagnostic() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val gate = CompletableDeferred<Unit>()
        val session = createSession(docs = docs, diagnostics = diagnostics, awaitDevicesGate = gate)

        session.updateEncrypt(false)
        session.prepare(hasExportableDevices = true)
        assertEquals(R.string.backup_preparing, session.progress)

        session.close()
        assertNull(session.progress)

        val events = diagnostics.recentEvents()
        val started = events.single { it.event == "backup.export.prepare.started" }
        val cancelled = events.single { it.event == "backup.export.prepare.cancelled" }
        assertNotNull(started.opId)
        assertEquals(started.opId, cancelled.opId)

        val countAfterCancel = events.size
        session.prepare(hasExportableDevices = true)
        assertNull(session.progress)
        assertEquals(countAfterCancel, diagnostics.recentEvents().size)
    }

    @Test
    fun cancelSaveScrubsBufferPreservesDraftClearsOpIdAndSilentlyCleansUpLatePickerResult() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)

        session.updateIncludeSettings(false)
        session.updateExportPassword("strong-pass")
        session.updateExportConfirmation("strong-pass")
        session.prepare(hasExportableDevices = true)

        val saveStep = session.step as BackupStep.Save
        val preparedBytes = saveStep.bytes
        assertTrue(session.isAwaitingSavePicker)
        assertFalse(session.isWorking)
        assertTrue(session.consumeSavePickerLaunch(saveStep))
        val cancelledOpId = diagnostics.recentEvents().last { it.event == "backup.export.prepare.started" }.opId
        assertNotNull(cancelledOpId)

        session.cancelSave()

        assertEquals(BackupStep.Start, session.step)
        assertFalse(session.isAwaitingSavePicker)
        assertTrue(preparedBytes.all { it == 0.toByte() })
        assertFalse(session.includeSettings)
        assertEquals("strong-pass", session.exportPassword)
        assertEquals("strong-pass", session.exportConfirmation)
        val cancelEvent = diagnostics.recentEvents().last { it.event == "backup.export.write.cancelled" }
        assertEquals(cancelledOpId, cancelEvent.opId)
        assertEquals("user", cancelEvent.fields["reason"])

        // Clearing operationId ensures a subsequent picker failure gets a fresh correlation ID.
        session.pickerFailed(IOException("picker unavailable"))
        assertNotNull(session.error?.opId)
        assertNotEquals(cancelledOpId, session.error?.opId)
        session.dismissError()

        // A late CreateDocument result from the already-cancelled picker must delete the empty file
        // silently instead of showing a misleading "app restarted" interruption dialog.
        session.save("content://backup/late-after-cancel")
        assertNull(session.error)
        assertEquals(listOf("content://backup/late-after-cancel"), docs.deleted)
        val lateEvent = diagnostics.recentEvents().last { it.event == "backup.export.write.late_result_discarded" }
        assertNull(lateEvent.opId)

        // Resetting savePickerLaunchedFor allows a new export attempt to launch normally.
        session.prepare(hasExportableDevices = true)
        val retrySave = session.step as BackupStep.Save
        assertTrue(session.consumeSavePickerLaunch(retrySave))
    }

    @Test
    fun coveringRouteCancelsPendingSaveAndDiscardsBackgroundPrepareWithoutAutoLaunch() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)

        session.updateIncludeSettings(false)
        session.updateExportPassword("keep-draft")
        session.updateExportConfirmation("keep-draft")
        session.prepare(hasExportableDevices = true)
        val saveStep = session.step as BackupStep.Save
        val preparedBytes = saveStep.bytes
        assertTrue(session.consumeSavePickerLaunch(saveStep))

        session.setRouteForeground(false)

        assertEquals(BackupStep.Start, session.step)
        assertFalse(session.isAwaitingSavePicker)
        assertTrue(preparedBytes.all { it == 0.toByte() })
        assertFalse(session.includeSettings)
        assertEquals("keep-draft", session.exportPassword)
        assertEquals("keep-draft", session.exportConfirmation)
        val coveredCancel = diagnostics.recentEvents().last { it.event == "backup.export.write.cancelled" }
        assertEquals("route_covered", coveredCancel.fields["reason"])

        session.save("content://backup/late-after-cover")
        assertNull(session.error)
        assertEquals(listOf("content://backup/late-after-cover"), docs.deleted)

        session.setRouteForeground(true)
        assertEquals(BackupStep.Start, session.step)

        // Covering Backup while prepare() is still running (beyond the 200ms exit transition)
        // must discard the prepared bytes as soon as prepare() finishes so returning never pops up a picker.
        val bgDiagnostics = DiagnosticRecorder()
        val gate = CompletableDeferred<Unit>()
        val bgSession = createSession(docs = docs, diagnostics = bgDiagnostics, awaitDevicesGate = gate)
        bgSession.updateExportPassword("bg-pass")
        bgSession.updateExportConfirmation("bg-pass")
        bgSession.prepare(hasExportableDevices = true)
        assertEquals(R.string.backup_preparing, bgSession.progress)
        assertTrue(bgSession.isWorking)
        assertFalse(bgSession.isAwaitingSavePicker)

        bgSession.setRouteForeground(false)
        gate.complete(Unit)

        assertEquals(BackupStep.Start, bgSession.step)
        assertNull(bgSession.progress)
        assertFalse(bgSession.isAwaitingSavePicker)
        assertEquals("bg-pass", bgSession.exportPassword)
        assertEquals("bg-pass", bgSession.exportConfirmation)
        val bgEvents = bgDiagnostics.recentEvents()
        val started = bgEvents.single { it.event == "backup.export.prepare.started" }
        val completed = bgEvents.single { it.event == "backup.export.prepare.completed" }
        val cancelled = bgEvents.single { it.event == "backup.export.write.cancelled" }
        assertNotNull(started.opId)
        assertEquals(started.opId, completed.opId)
        assertEquals(started.opId, cancelled.opId)
        assertEquals("route_covered", cancelled.fields["reason"])

        bgSession.pickerFailed(IOException("later failure"))
        assertNotEquals(started.opId, bgSession.error?.opId)

        bgSession.setRouteForeground(true)
        assertEquals(BackupStep.Start, bgSession.step)

        // Returning to Backup before prepare() finishes allows the export to proceed normally.
        val returnGate = CompletableDeferred<Unit>()
        val returnSession = createSession(docs = docs, awaitDevicesGate = returnGate)
        returnSession.updateEncrypt(false)
        returnSession.prepare(hasExportableDevices = true)
        returnSession.setRouteForeground(false)
        returnSession.setRouteForeground(true)
        returnGate.complete(Unit)
        val readySave = returnSession.step as BackupStep.Save
        assertTrue(returnSession.isAwaitingSavePicker)
        assertTrue(returnSession.consumeSavePickerLaunch(readySave))
    }

    @Test
    fun inFlightWriteIgnoresCancelSaveRouteCoverAndNullCallback() {
        val docs = MemoryDocumentStore()
        val manualIo = ManualDispatcher()
        val session = createSession(docs = docs, ioDispatcher = manualIo)

        session.updateEncrypt(false)
        session.prepare(hasExportableDevices = true)
        manualIo.drain()
        val saveStep = session.step as BackupStep.Save
        assertTrue(session.isAwaitingSavePicker)
        assertTrue(session.consumeSavePickerLaunch(saveStep))

        session.save("content://backup/in-flight")
        assertEquals(R.string.backup_writing, session.progress)
        assertTrue(session.isWorking)
        assertFalse(session.isAwaitingSavePicker)
        assertFalse(session.consumeSavePickerLaunch(saveStep))

        // Cancel, route-cover, and stray null picker callbacks must never zero bytes mid-write.
        session.cancelSave()
        session.setRouteForeground(false)
        session.save(null)
        assertTrue(session.step === saveStep)
        assertEquals(R.string.backup_writing, session.progress)
        assertTrue(saveStep.bytes.any { it != 0.toByte() })

        manualIo.drain()
        assertEquals(BackupStep.Start, session.step)
        assertNull(session.progress)
        assertEquals(BackupNotice.Exported, session.notice)
        assertTrue(saveStep.bytes.all { it == 0.toByte() })
        val written = docs.files["content://backup/in-flight"]
        assertNotNull(written)
        assertTrue(BackupArchive.read(ByteArrayInputStream(written!!)) is BackupArchive.Plain)
    }

    @Test
    fun completedExportAndRestoreDoNotLeakOpIdIntoSubsequentPickerEvents() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val session = createSession(docs = docs, diagnostics = diagnostics)

        // Completed export shares one opId across prepare and write, then stops leaking it.
        session.updateEncrypt(false)
        session.prepare(hasExportableDevices = true)
        session.save("content://backup/exported")
        assertEquals(BackupStep.Start, session.step)
        val prepareOpId = diagnostics.recentEvents().last { it.event == "backup.export.prepare.completed" }.opId
        val writeOpId = diagnostics.recentEvents().last { it.event == "backup.export.write.completed" }.opId
        assertNotNull(prepareOpId)
        assertEquals(prepareOpId, writeOpId)

        session.pickerFallback("android.intent.action.GET_CONTENT", IOException("no SAF"))
        assertNull(diagnostics.recentEvents().last { it.event == "backup.picker.fallback" }.opId)

        session.pickerFailed(IOException("picker unavailable"))
        val pickerFailAfterExportOpId = session.error?.opId
        assertNotNull(pickerFailAfterExportOpId)
        assertNotEquals(writeOpId, pickerFailAfterExportOpId)
        assertEquals(
            pickerFailAfterExportOpId,
            diagnostics.recentEvents().last { it.event == "backup.picker.failed" }.opId,
        )
        session.dismissError()

        // Completed multi-step locked restore preserves one opId through wrong-password retry and
        // commit, then stops leaking it once back at Start.
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        docs.files["content://backup/locked-opid"] = BackupArchive.encode(backup, "right-pass".toCharArray())
        session.open("content://backup/locked-opid")
        val readOpId = diagnostics.recentEvents().last { it.event == "backup.restore.read.completed" }.opId
        assertNotNull(readOpId)

        session.updateUnlockPassword("wrong-pass")
        session.unlock()
        assertEquals(readOpId, session.error?.opId)
        assertEquals(readOpId, diagnostics.recentEvents().last { it.event == "backup.restore.unlock.failed" }.opId)

        session.updateUnlockPassword("right-pass")
        session.unlock()
        val review = session.step as BackupStep.Review
        assertEquals(readOpId, review.opId)
        assertEquals(readOpId, diagnostics.recentEvents().last { it.event == "backup.restore.unlock.completed" }.opId)

        val plan = review.contents.plan(emptyList(), review.selection)
        session.confirm(plan)
        assertEquals(BackupStep.Start, session.step)
        assertEquals(readOpId, diagnostics.recentEvents().last { it.event == "backup.restore.commit.completed" }.opId)

        session.pickerFallback("android.intent.action.GET_CONTENT", IOException("no SAF"))
        assertNull(diagnostics.recentEvents().last { it.event == "backup.picker.fallback" }.opId)

        session.pickerFailed(IOException("picker unavailable"))
        val pickerFailAfterRestoreOpId = session.error?.opId
        assertNotNull(pickerFailAfterRestoreOpId)
        assertNotEquals(readOpId, pickerFailAfterRestoreOpId)
        assertNotEquals(pickerFailAfterExportOpId, pickerFailAfterRestoreOpId)
    }

    @Test
    fun startTerminalFailuresAndPickerFailuresNeverLeakOpIdWhileSavePickerFailureCorrelatesWithPrepare() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        var failDevices = true
        val session = createSession(
            docs = docs,
            diagnostics = diagnostics,
            devicesErrorProvider = { if (failDevices) IOException("store unreadable") else null },
        )

        // 1. Failed export.prepare stays on Start and must not leak its opId.
        session.updateEncrypt(false)
        session.prepare(hasExportableDevices = true)
        val prepareFailOpId = session.error?.opId
        assertNotNull(prepareFailOpId)
        session.dismissError()
        session.pickerFallback("android.intent.action.GET_CONTENT", IOException("no SAF"))
        assertNull(diagnostics.recentEvents().last { it.event == "backup.picker.fallback" }.opId)
        session.pickerFailed(IOException("no picker"))
        val pickerOp1 = session.error?.opId
        assertNotNull(pickerOp1)
        assertNotEquals(prepareFailOpId, pickerOp1)
        session.dismissError()

        // 2. Consecutive pickerFailed calls from Start must each receive a distinct opId.
        session.pickerFailed(IOException("still no picker"))
        val pickerOp2 = session.error?.opId
        assertNotNull(pickerOp2)
        assertNotEquals(pickerOp1, pickerOp2)
        session.dismissError()

        // 3. Failed export.write returns to Start and must not leak its opId.
        failDevices = false
        docs.failWrite = true
        session.prepare(hasExportableDevices = true)
        session.save("content://backup/write-fail")
        val writeFailOpId = session.error?.opId
        assertNotNull(writeFailOpId)
        session.dismissError()
        session.pickerFailed(IOException("after write fail"))
        assertNotEquals(writeFailOpId, session.error?.opId)
        session.dismissError()

        // 4. Failed restore.read stays on Start and must not leak its opId.
        docs.failWrite = false
        session.open("content://backup/missing")
        val readFailOpId = session.error?.opId
        assertNotNull(readFailOpId)
        session.dismissError()
        session.pickerFailed(IOException("after read fail"))
        assertNotEquals(readFailOpId, session.error?.opId)
        session.dismissError()

        // 5. Interrupted save after process death stays on Start and must not leak its opId.
        session.save("content://backup/orphan")
        val interruptedOpId = session.error?.opId
        assertNotNull(interruptedOpId)
        session.dismissError()
        session.pickerFailed(IOException("after interrupted save"))
        assertNotEquals(interruptedOpId, session.error?.opId)
        session.dismissError()

        // 6. pickerFailed during BackupStep.Save correlates with export.prepare, scrubs bytes,
        // returns to Start, and does not leak that opId into a subsequent picker failure.
        session.prepare(hasExportableDevices = true)
        val saveStep = session.step as BackupStep.Save
        val preparedBytes = saveStep.bytes
        val saveOpId = saveStep.opId
        session.pickerFailed(IOException("CreateDocument unavailable"))
        assertEquals(BackupStep.Start, session.step)
        assertTrue(preparedBytes.all { it == 0.toByte() })
        assertEquals(saveOpId, session.error?.opId)
        assertEquals(saveOpId, diagnostics.recentEvents().last { it.event == "backup.picker.failed" }.opId)
        session.dismissError()

        session.pickerFallback("android.intent.action.GET_CONTENT", IOException("no SAF"))
        assertNull(diagnostics.recentEvents().last { it.event == "backup.picker.fallback" }.opId)
        session.pickerFailed(IOException("subsequent picker fail"))
        assertNotEquals(saveOpId, session.error?.opId)
    }

    @Test
    fun tooLargeExportAndImportMapToDirectionSpecificMessages() {
        val docs = MemoryDocumentStore()
        val diagnostics = DiagnosticRecorder()
        val oversizedDevices = List(513) { index ->
            peer.copy(id = UUID.randomUUID().toString(), name = "Workstation $index")
        }
        val session = createSession(
            docs = docs,
            diagnostics = diagnostics,
            initialDevices = oversizedDevices,
        )

        session.updateExportPassword("keep-pass")
        session.updateExportConfirmation("keep-pass")
        session.prepare(hasExportableDevices = true)

        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_export_too_large, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        assertEquals("keep-pass", session.exportPassword)
        assertEquals("keep-pass", session.exportConfirmation)
        val exportTooLargeEvent = diagnostics.recentEvents().last { it.event == "backup.export.prepare.failed" }
        assertEquals("BackupTooLarge", exportTooLargeEvent.fields["errorType"])
        assertEquals(session.error?.opId, exportTooLargeEvent.opId)

        // Following the error guidance to back up app settings only succeeds without losing the draft.
        session.updateIncludeDevices(false)
        session.prepare(hasExportableDevices = true)
        assertTrue(session.step is BackupStep.Save)
        assertNull(session.error)
        session.cancelSave()

        // Import-side BackupTooLarge continues to surface the import-specific guidance.
        docs.files["content://backup/oversized"] = ByteArray(5 * 1024 * 1024)
        session.open("content://backup/oversized")
        assertEquals(BackupStep.Start, session.step)
        assertEquals(R.string.backup_too_large, session.error?.messageRes)
        assertNotNull(session.error?.opId)
        val importTooLargeEvent = diagnostics.recentEvents().last { it.event == "backup.restore.read.failed" }
        assertEquals("BackupTooLarge", importTooLargeEvent.fields["errorType"])
        assertEquals(session.error?.opId, importTooLargeEvent.opId)

        // Non-size prepare failures continue to surface backup_prepare_error.
        val prepareErrorSession = createSession(
            docs = docs,
            devicesErrorProvider = { IOException("store unreadable") },
        )
        prepareErrorSession.updateEncrypt(false)
        prepareErrorSession.prepare(hasExportableDevices = true)
        assertEquals(BackupStep.Start, prepareErrorSession.step)
        assertEquals(R.string.backup_prepare_error, prepareErrorSession.error?.messageRes)
    }

    @Test
    fun restoreCommitMapsDevicesChangedAndStorageFailures() {
        val backup = BackupContents(
            createdAtMillis = 10L,
            source = "Old Phone",
            appVersion = "0.9.5",
            devices = listOf(peer),
            settings = PortableSettings.from(AppUiSettings(themePreference = ThemePreference.DARK)),
        )
        val plan = backup.plan(emptyList(), RestoreSelection(backup))

        val changedSession = createSession(
            docs = MemoryDocumentStore(),
            restoreDevicesError = DevicesChanged(),
        )
        changedSession.confirm(plan)
        assertEquals(R.string.backup_changed, changedSession.error?.messageRes)
        assertNotNull(changedSession.error?.opId)

        val storageErrorSession = createSession(
            docs = MemoryDocumentStore(),
            restoreDevicesError = IOException("disk full"),
        )
        storageErrorSession.confirm(plan)
        assertEquals(R.string.backup_restore_error, storageErrorSession.error?.messageRes)
        assertNotNull(storageErrorSession.error?.opId)
    }

    private fun createSession(
        docs: MemoryDocumentStore,
        diagnostics: DiagnosticRecorder = DiagnosticRecorder(),
        initialDevices: List<DeviceProfile> = listOf(peer),
        restoreDevicesError: Exception? = null,
        settingsError: Exception? = null,
        localeRefreshError: Throwable? = null,
        awaitDevicesGate: CompletableDeferred<Unit>? = null,
        devicesErrorProvider: () -> Exception? = { null },
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
    ): BackupSession {
        val service = BackupService(
            documents = docs,
            devices = object : BackupDeviceStore {
                private var stored = initialDevices
                override suspend fun awaitReadyDevices(): List<DeviceProfile> {
                    awaitDevicesGate?.await()
                    devicesErrorProvider()?.let { throw it }
                    return stored
                }
                override suspend fun restore(base: DeviceRestoreBase, devices: List<DeviceProfile>): List<DeviceProfile> {
                    restoreDevicesError?.let { throw it }
                    stored = devices
                    return stored
                }
            },
            preferences = object : BackupSettingsStore {
                private var stored = AppUiSettings(defaultLocalDeviceName = "Phone")
                override suspend fun awaitCurrentSettings(): AppUiSettings = stored
                override suspend fun restore(snapshot: PortableSettings): SettingsRestoreResult {
                    settingsError?.let { throw it }
                    stored = snapshot.applyTo(stored)
                    return SettingsRestoreResult(localeRefreshError = localeRefreshError)
                }
            },
            onDevicesRestored = { _, _ -> },
            cryptoDispatcher = Dispatchers.Unconfined,
            appVersion = "0.9.5",
        )
        return BackupSession(
            service = service,
            diagnostics = diagnostics,
            mainDispatcher = Dispatchers.Unconfined,
            ioDispatcher = ioDispatcher,
            cryptoDispatcher = Dispatchers.Unconfined,
        )
    }

    private class ManualDispatcher : CoroutineDispatcher() {
        private val queue = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            queue.addLast(block)
        }

        fun drain() {
            while (queue.isNotEmpty()) {
                queue.removeFirst().run()
            }
        }
    }

    private class MemoryDocumentStore : BackupDocumentStore {
        val files = mutableMapOf<String, ByteArray>()
        val deleted = mutableListOf<String>()
        var failWrite = false

        override fun openInput(uri: String): InputStream {
            AndroidBackupDocumentStore.ensureContentScheme(uriSchemeOrNull(uri))
            return ByteArrayInputStream(files[uri] ?: throw IOException("Missing $uri"))
        }

        override fun openOutput(uri: String): OutputStream {
            AndroidBackupDocumentStore.ensureContentScheme(uriSchemeOrNull(uri))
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

        private fun uriSchemeOrNull(uri: String): String? =
            uri.indexOf(':').takeIf { it > 0 }?.let { uri.substring(0, it) }
    }

    companion object {
        private val ca by lazy { TestCertificateAuthority.generateWindSendPair().caPem }
    }
}
