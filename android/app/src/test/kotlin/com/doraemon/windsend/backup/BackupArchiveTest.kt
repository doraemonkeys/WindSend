package com.doraemon.windsend.backup

import com.doraemon.windsend.data.DeviceRestoreBase
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.platform.FilePickerPreference
import com.doraemon.windsend.platform.VpnRouting
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.tls.TestCertificateAuthority
import com.doraemon.windsend.runtime.AppUiSettings
import com.doraemon.windsend.runtime.PortableSettings
import com.doraemon.windsend.runtime.PullSyncTarget
import com.doraemon.windsend.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.util.UUID

class BackupArchiveTest {
    private val device = DeviceProfile(
        id = UUID.randomUUID().toString(), name = "桌面", ip = "192.168.1.20",
        secretKeyHex = "c2".repeat(32), trustedCertificatePem = ca,
        autoSelect = false, unfolded = false, uploadThreads = 3, actionPasteFile = false,
    )
    private val relay = device.copy(
        id = UUID.randomUUID().toString(), name = "Relay", ip = "", secretKeyHex = "ac".repeat(32),
        enableRelay = true, onlyUseRelay = true, relayServerAddress = "relay.example:6778", relaySecretKey = "test-key",
    )
    private val settings = AppUiSettings(
        themePreference = ThemePreference.DARK,
        localDeviceName = "Work Phone",
        hasCustomLocalDeviceName = true,
        fileSaveTreeUri = "content://local/grant",
        imageSaveTreeUri = "content://images/grant",
        notificationPermissionPrompted = true,
        pullSyncTarget = PullSyncTarget.Specific(relay.id),
        vpnRouting = VpnRouting.LAN_ONLY,
        filePickerPreference = FilePickerPreference.CustomApp("org.example.files"),
    )
    private val contents = BackupContents(1L, "测试手机", "0.9", listOf(relay, device), PortableSettings.from(settings))

    @Test
    fun encryptedRoundTripAuthenticatesPasswordAndPacketWithoutExposingMetadata() {
        val password = "测试 pass 🦊".toCharArray()
        val bytes = BackupArchive.encode(contents, password)
        val encoded = bytes.decodeToString()
        for (secret in listOf(contents.source, device.name, device.secretKeyHex, relay.relaySecretKey!!, String(password))) {
            assertFalse(encoded.contains(secret))
        }
        val locked = BackupArchive.read(bytes.inputStream()) as BackupArchive.Locked
        assertEquals(contents, locked.unlock(password))
        assertThrows(UnlockFailed::class.java) { locked.unlock("wrong".toCharArray()) }
        val offset = encoded.indexOf("\"packet\":\"") + "\"packet\":\"".length
        val changed = encoded.replaceRange(offset, offset + 1, if (encoded[offset] == 'A') "B" else "A")
        val modified = BackupArchive.read(changed.byteInputStream()) as BackupArchive.Locked
        assertThrows(UnlockFailed::class.java) { modified.unlock(password) }
    }

    @Test
    fun plainRoundTripKeepsOrderAndExcludesPermissionStateAndDefaultHardwareName() {
        for (snapshot in listOf(contents, contents.copy(settings = null), contents.copy(devices = emptyList()))) {
            val encoded = BackupArchive.encode(snapshot, null)
            assertFalse(encoded.decodeToString().contains("content://"))
            val restored = BackupArchive.read(encoded.inputStream()) as BackupArchive.Plain
            assertEquals(snapshot, restored.contents)
        }
        val destination = AppUiSettings(
            localDeviceName = "Pixel 9",
            hasCustomLocalDeviceName = false,
            imageSaveTreeUri = "content://other/grant",
        )
        val restoredCustom = contents.settings!!.applyTo(destination, defaultLocalDeviceName = "Pixel 9")
        assertEquals(settings.filePickerPreference, restoredCustom.filePickerPreference)
        assertEquals(settings.themePreference, restoredCustom.themePreference)
        assertEquals("Work Phone", restoredCustom.localDeviceName)
        assertTrue(restoredCustom.hasCustomLocalDeviceName)
        assertEquals(destination.saveDirectories, restoredCustom.saveDirectories)
        assertFalse(restoredCustom.notificationPermissionPrompted)

        val defaultNamedSource = PortableSettings.from(
            AppUiSettings(localDeviceName = "Pixel 7", hasCustomLocalDeviceName = false),
        )
        assertNull(defaultNamedSource.localDeviceName)
        val restoredDefault = defaultNamedSource.applyTo(destination, defaultLocalDeviceName = "Pixel 9")
        assertEquals("Pixel 9", restoredDefault.localDeviceName)
        assertFalse(restoredDefault.hasCustomLocalDeviceName)
    }

    @Test
    fun rejectsMalformedOrIncompatibleFilesBeforePreview() {
        val text = BackupArchive.encode(contents, null).decodeToString()
        assertThrows(UnsupportedBackup::class.java) {
            BackupArchive.read(text.replace("\"version\":1", "\"version\":2").byteInputStream())
        }
        for (invalid in listOf(
            text.dropLast(1), "{}", text.replace("WindSend.Android", "OtherApp"),
            text.replace(device.secretKeyHex, "bad-key"), text.replace("BEGIN CERTIFICATE", "NONE"),
            text.replace(device.id, relay.id), text.replace(device.name, relay.name),
            text.replace("\"uploadThreads\":3", "\"uploadThreads\":0"), text.replace("relay.example:6778", "missing"),
            text.replace("org.example.files", "bad!"), text.replace("\"historyMaxDays\":30", "\"historyMaxDays\":-1"),
            text.replace("Work Phone", "   "),
        )) {
            assertThrows(Exception::class.java) { BackupArchive.read(invalid.byteInputStream()) }
        }
        assertThrows(BackupTooLarge::class.java) { BackupArchive.read(ByteArray(5 * 1024 * 1024).inputStream()) }
        val emptyReadStream = object : InputStream() {
            override fun read(): Int = -1
            override fun read(b: ByteArray, off: Int, len: Int): Int = 0
        }
        assertThrows(IOException::class.java) { BackupArchive.read(emptyReadStream) }
    }

    @Test
    fun onlyChosenDevicesAreAddedAndMissingTargetsNeverFallBackToAnotherPeer() {
        val plan = contents.plan(emptyList(), RestoreSelection(setOf(device.id), includeSettings = true))
        assertEquals(listOf(device), plan.devices)
        assertEquals(PullSyncTarget.Disabled, plan.settings!!.pullTarget)
        val onlySettings = contents.plan(emptyList(), RestoreSelection(emptySet(), includeSettings = true))
        assertTrue(onlySettings.devices.isEmpty())
        assertFalse(onlySettings.hasDeviceChanges)
        assertTrue(onlySettings.canApply)
        val disabled = contents.plan(emptyList(), RestoreSelection(emptySet(), includeSettings = false))
        assertFalse(disabled.canApply)
    }

    @Test
    fun rePairedDevicePreservesLocalIdentityAndUnrelatedNameCollisionsGetSuffixes() {
        val existing = relay.copy(id = UUID.randomUUID().toString(), name = "Current", unfolded = true)
        val unrelated = device.copy(id = UUID.randomUUID().toString(), secretKeyHex = "be".repeat(32))
        val local = listOf(unrelated, existing)
        val all = RestoreSelection(contents)
        val skip = contents.plan(local, all)
        assertEquals(local + device.copy(name = "桌面 (2)"), skip.devices)
        assertEquals(1, skip.skipped)
        assertEquals(PullSyncTarget.Specific(existing.id), skip.settings!!.pullTarget)
        val update = contents.plan(local, all.copy(conflicts = ConflictPolicy.UPDATE, includeSettings = false))
        assertEquals(relay.copy(id = existing.id), update.updated.single())
        assertEquals(unrelated, update.devices.first())
        assertEquals(null, update.settings)
        val again = contents.plan(update.devices, all.copy(includeSettings = false))
        assertEquals(2, again.skipped)
        assertFalse(again.canApply)
    }

    @Test
    fun swappedDeviceNamesReleaseOldNamesBeforeConflictResolution() {
        val localA = device.copy(name = "Office")
        val localB = relay.copy(name = "Home")
        val backupA = localA.copy(name = "Home")
        val backupB = localB.copy(name = "Office")
        val swapped = contents.copy(devices = listOf(backupA, backupB), settings = null)
        val plan = swapped.plan(
            local = listOf(localA, localB),
            selection = RestoreSelection(
                ids = setOf(backupA.id, backupB.id),
                includeSettings = false,
                conflicts = ConflictPolicy.UPDATE,
            ),
        )
        assertTrue(plan.renamed.isEmpty())
        assertEquals(listOf("Home", "Office"), plan.devices.map { it.name })
    }

    @Test
    fun unreadableDeviceStoreProducesReplaceUnreadablePlan() {
        val selection = RestoreSelection(contents)
        val plan = contents.plan(DeviceStoreState.Failed, selection)
        assertEquals(DeviceRestoreBase.ReplaceUnreadable, plan.base)
        assertEquals(2, plan.added)
        assertTrue(plan.hasDeviceChanges)
        assertEquals(listOf(relay, device), plan.devices)

        val settingsOnly = contents.plan(DeviceStoreState.Failed, RestoreSelection(emptySet(), includeSettings = true))
        assertEquals(DeviceRestoreBase.ReplaceUnreadable, settingsOnly.base)
        assertFalse(settingsOnly.hasDeviceChanges)
        assertTrue(settingsOnly.canApply)
    }

    @Test
    fun firstDeviceChoiceNeverAuthorizesAnUnrelatedLocalFirstDevice() {
        val backup = contents.copy(settings = contents.settings!!.withTarget(PullSyncTarget.FirstDevice))
        val all = RestoreSelection(backup)
        assertEquals(PullSyncTarget.FirstDevice, backup.plan(emptyList(), all).settings!!.pullTarget)
        val plan = backup.plan(listOf(device), all)
        assertEquals(PullSyncTarget.Specific(relay.id), plan.settings!!.pullTarget)
        val replaced = backup.plan(listOf(relay.copy(secretKeyHex = device.secretKeyHex)), all)
        assertEquals(PullSyncTarget.Disabled, replaced.settings!!.pullTarget)
    }

    companion object {
        private val ca by lazy { TestCertificateAuthority.generateWindSendPair().caPem }
    }
}
