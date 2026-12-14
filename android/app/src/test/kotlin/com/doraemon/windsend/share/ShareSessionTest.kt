package com.doraemon.windsend.share

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticOperationContext
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.protocol.ProtocolException
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.protocol.transfer.ConnectionMode
import com.doraemon.windsend.protocol.transfer.UploadResult
import com.doraemon.windsend.transfer.CompletedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class ShareSessionTest {
    private val a = DeviceProfile("a", "Office", "127.0.0.1", secretKeyHex = "11".repeat(32), trustedCertificatePem = "test")
    private val b = a.copy(id = "b", name = "Office")
    private val text = SharedPayload.TextOnly("test message")
    private val files = SharedPayload.Files(emptyList(), companionText = "caption")
    private val devices = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Ready(listOf(a, b)))
    private val diagnostics = DiagnosticRecorder(initialMinLevel = DiagnosticLevel.DEBUG)
    private val transport = FakeTransport()

    private fun CoroutineScope.session(
        target: ShareTarget = ShareTarget.Standard,
        payload: SharedPayload = text,
        start: ShareStart = ShareStart.Fresh("share-id", target),
        retryDeviceLoad: suspend () -> Unit = {},
    ) = ShareSession(this, devices, start, payload, transport, diagnostics, retryDeviceLoad)

    private fun ShareSession.saved() = ShareCheckpoint.restore(checkpoint().encode()) { error("Invalid checkpoint") }

    @Test
    fun failedReadEndsLoadingAndRetryPreservesTheExplicitTarget() = runBlocking {
        devices.value = DeviceStoreState.Loading
        val share = session(ShareTarget.Direct(b.id)) { devices.value = DeviceStoreState.Ready(listOf(a)) }
        devices.value = DeviceStoreState.Failed
        yield()
        assertTrue(share.state.value is ShareSheetState.DeviceLoadFailed)
        share.retry()
        yield()
        assertEquals(ShareSheetState.SelectDevice(listOf(a), PickerReason.TargetUnavailable), share.state.value)
        assertTrue(transport.sent.isEmpty())
        share.close(ShareCloseReason.DISMISS)
        Unit
    }

    @Test
    fun warmSingleAndValidShortcutResolveBeforeFirstFrameWithoutConfirmation() = runBlocking {
        devices.value = DeviceStoreState.Ready(listOf(a))
        val ordinary = session()
        assertEquals(ShareSheetState.Sending(a), ordinary.state.value)
        devices.value = DeviceStoreState.Ready(listOf(a, b))
        val shortcut = session(ShareTarget.fromShortcut(ShareShortcutPlanner.shortcutIdForDevice(b.id)))
        assertEquals(ShareSheetState.Sending(b), shortcut.state.value)
        yield()
        assertEquals(ShareSessionState.Completed(a), ordinary.state.value)
        assertEquals(ShareSessionState.Completed(b), shortcut.state.value)
        assertEquals(listOf(a.id, b.id), transport.used)
        assertEquals(listOf(a.id to text.text, b.id to text.text), transport.sent)
    }

    @Test
    fun choosingTheDisplayedSuffixSendsOnceToThatIdEvenIfOrderChanges() = runBlocking {
        val prefix = "Studio-Design-Workstation-Pro-2026-"
        val east = a.copy(name = prefix + "East")
        val west = b.copy(name = prefix + "West")
        devices.value = DeviceStoreState.Ready(listOf(east, west))
        val share = session()
        val picker = share.state.value as ShareSheetState.SelectDevice
        val choice = picker.devices.single { it.name.endsWith("West") }
        devices.value = DeviceStoreState.Ready(listOf(west, east))
        share.select(choice)
        share.select(east)
        yield()
        assertEquals(listOf(west.id to text.text), transport.sent)
        assertEquals(ShareSessionState.Completed(west), share.state.value)
    }

    @Test
    fun staleAndMalformedShortcutsAlwaysRequireAChoiceEvenWithOnePeer() = runBlocking {
        devices.value = DeviceStoreState.Ready(listOf(b))
        for (id in listOf("device:a", "device:", "unknown", "", null)) {
            val share = session(ShareTarget.fromShortcut(id))
            assertEquals(
                ShareSheetState.SelectDevice(listOf(b), PickerReason.TargetUnavailable),
                share.state.value,
            )
            assertTrue(share.close(ShareCloseReason.DISMISS))
            share.select(b)
        }
        yield()
        assertTrue(transport.used.isEmpty())
        assertTrue(transport.sent.isEmpty())
        assertEquals(5, diagnostics.recentEvents(query = "share.direct_target.missing").size)
    }

    @Test
    fun coldStaleShortcutWaitsForOneManualTapAndIgnoresDoubleTap() = runBlocking {
        devices.value = DeviceStoreState.Loading
        val share = session(ShareTarget.Direct(a.id))
        yield()
        devices.value = DeviceStoreState.Ready(listOf(b))
        yield()
        assertTrue(share.state.value is ShareSheetState.SelectDevice)
        assertTrue(transport.used.isEmpty())
        share.select(b)
        share.select(b)
        yield()
        assertEquals(listOf(b.id to text.text), transport.sent)
        assertEquals(ShareSessionState.Completed(b), share.state.value)
        val selection = diagnostics.recentEvents(query = "share.target.selected").single()
        assertEquals("share-id", selection.opId)
        assertEquals(b.id, selection.deviceId)
        assertEquals(DiagnosticLevel.INFO, selection.level)
    }

    @Test
    fun noDevicesNeverOffersASend() = runBlocking {
        devices.value = DeviceStoreState.Ready(emptyList())
        for (target in listOf(ShareTarget.Standard, ShareTarget.Direct(a.id), ShareTarget.InvalidShortcut)) {
            val share = session(target)
            assertEquals(ShareSheetState.NoDevices, share.state.value)
            share.select(b)
            share.retry()
        }
        yield()
        assertTrue(transport.used.isEmpty())
    }

    @Test(timeout = 5000)
    fun coldSinglePeerStartsAsSoonAsHydrationCompletes() = runBlocking {
        devices.value = DeviceStoreState.Loading
        val share = session()
        assertEquals(ShareSheetState.LoadingDevices, share.state.value)
        yield()
        devices.value = DeviceStoreState.Ready(listOf(b))
        share.state.first { it is ShareSessionState.Completed }
        assertEquals(listOf(b.id to text.text), transport.sent)
        assertEquals(ShareSessionState.Completed(b), share.state.value)
    }

    @Test
    fun cancellationWinsAgainstHydrationEvenWhenTheResumeIsAlreadyQueued() = runBlocking {
        for (target in listOf(ShareTarget.Standard, ShareTarget.Direct(a.id))) {
            for (readyFirst in listOf(false, true)) {
                devices.value = DeviceStoreState.Loading
                val share = session(target, files)
                yield()
                val ready = DeviceStoreState.Ready(listOf(a))
                if (readyFirst) devices.value = ready
                assertTrue(share.close(ShareCloseReason.DISMISS))
                if (!readyFirst) devices.value = ready
                yield()
                assertEquals(ShareSessionState.Closed(ShareSheetState.LoadingDevices), share.state.value)
                assertFalse(share.close(ShareCloseReason.DISMISS))
            }
        }
        assertTrue(transport.used.isEmpty())
        assertTrue(transport.uploaded.isEmpty())
    }

    @Test
    fun cancellingDuringEnvironmentWaitPreventsBothKindsOfSend() = runBlocking {
        transport.ready = CompletableDeferred()
        val shares = listOf(text, files).map { session(ShareTarget.Direct(b.id), it) }
        yield()
        assertEquals(2, transport.used.size)
        shares.forEach { it.close(ShareCloseReason.DISMISS) }
        transport.ready.complete(Unit)
        yield()
        assertTrue(transport.sent.isEmpty())
        assertTrue(transport.uploaded.isEmpty())
        assertTrue(shares.all { it.state.value is ShareSessionState.Closed })
    }

    @Test
    fun selectionAndRetryRevalidateIdentityWithoutRedirecting() = runBlocking {
        val share = session()
        assertEquals(ShareSheetState.SelectDevice(listOf(a, b), PickerReason.ChooseDevice), share.state.value)
        devices.value = DeviceStoreState.Ready(listOf(b))
        share.select(a)
        assertEquals(ShareSheetState.SelectDevice(listOf(b), PickerReason.TargetUnavailable), share.state.value)
        transport.failText = true
        share.select(b)
        yield()
        assertTrue(share.state.value is ShareSheetState.Failed)
        devices.value = DeviceStoreState.Ready(listOf(a))
        share.retry()
        assertEquals(ShareSheetState.SelectDevice(listOf(a), PickerReason.TargetUnavailable), share.state.value)
        share.close(ShareCloseReason.DISMISS)
        share.retry()
        share.switchDevice()
        share.select(a)
        yield()
        assertEquals(listOf(b.id), transport.used)
        assertTrue(share.state.value is ShareSessionState.Closed)
    }

    @Test
    fun rejectedBackgroundHandoffLeavesUploadCancellableExactlyOnce() = runBlocking {
        val share = session(ShareTarget.Direct(b.id), files)
        yield()
        assertTrue((share.state.value as ShareSheetState.Sending).phase is ShareSendPhase.Uploading)
        assertFalse(share.handoff { _, _, _ -> false })
        assertTrue(share.close(ShareCloseReason.DISMISS))
        assertFalse(share.close(ShareCloseReason.DISMISS))
        assertFalse(share.handoff { _, _, _ -> true })
        assertEquals(1, transport.cancelCount)
        assertEquals(1, diagnostics.recentEvents(query = "share.cancelled").size)
        assertTrue(share.state.value is ShareSessionState.Closed)
    }

    @Test
    fun clearingTheSessionScopeCancelsAnUploadStillOwnedByTheSheet() = runBlocking {
        val lifecycle = Job(coroutineContext[Job])
        val share = CoroutineScope(coroutineContext + lifecycle).session(ShareTarget.Direct(b.id), files)
        yield()
        assertTrue((share.state.value as ShareSheetState.Sending).phase is ShareSendPhase.Uploading)
        lifecycle.cancel()
        lifecycle.join()
        assertEquals(1, transport.cancelCount)
        assertFalse(share.close(ShareCloseReason.DISMISS))
        assertTrue(share.state.value is ShareSessionState.Closed)
    }

    @Test
    fun acceptedHandoffTransfersCaptionOwnershipAndSurvivesActivityDestruction() = runBlocking {
        val share = session(ShareTarget.Direct(b.id), files)
        yield()
        assertTrue((share.state.value as ShareSheetState.Sending).phase is ShareSendPhase.Uploading)
        assertTrue(share.handoff { device, handle, payload ->
            assertEquals(b, device)
            assertEquals(TransferId("upload-id"), handle.transferId)
            assertEquals(files, payload)
            true
        })
        assertFalse(share.handoff { _, _, _ -> true })
        assertFalse(share.close(ShareCloseReason.DISMISS))
        transport.outcome.complete(success(b))
        yield()
        assertEquals(0, transport.cancelCount)
        assertEquals(1, diagnostics.recentEvents(query = "share.background_handoff.accepted").size)
        assertTrue(diagnostics.recentEvents(query = "share.cancelled").isEmpty())
        assertTrue(transport.sent.isEmpty())
        assertTrue(share.state.value is ShareSessionState.Closed)
    }

    @Test
    fun failedCaptionRetriesTextOnlyWithNewTraceAndNeverOffersHandoff() = runBlocking {
        transport.failText = true
        transport.outcome.complete(success(b))
        val share = session(ShareTarget.Direct(b.id), files)
        yield()
        assertTrue(share.state.value is ShareSheetState.CompanionTextFailed)
        share.switchDevice()
        share.select(a)
        transport.failText = false
        share.retry()
        assertEquals(ShareSheetState.Sending(b, ShareSendPhase.CompanionText), share.state.value)
        assertFalse(share.handoff { _, _, _ -> true })
        yield()
        assertEquals(1, diagnostics.recentEvents(query = "share.send.partial").size)
        assertEquals(1, diagnostics.recentEvents(query = "share.send.complete").size)
        assertEquals(listOf(b.id), transport.uploaded)
        assertEquals(listOf(b.id to "caption", b.id to "caption"), transport.sent)
        assertEquals("share-id", transport.opIds.first())
        assertNotEquals(transport.opIds.first(), transport.opIds.last())
        assertEquals(ShareSessionState.Completed(b), share.state.value)
    }

    @Test
    fun openingDiagnosticsAfterFailedRetryIsNotCancellation() = runBlocking {
        diagnostics.minLevel = DiagnosticLevel.INFO
        transport.failText = true
        val share = session()
        share.select(b)
        yield()
        share.retry()
        yield()
        val failed = share.state.value as ShareSheetState.Failed
        assertTrue(share.close(ShareCloseReason.DIAGNOSTICS))
        assertFalse(share.close(ShareCloseReason.DESTROYED))
        val events = diagnostics.recentEvents()
        assertTrue(events.any { it.event == "share.target.resolved" })
        assertTrue(events.any { it.event == "share.target.selected" })
        assertEquals(2, events.count { it.event == "share.send.failed" })
        assertFalse(events.any { it.event == "share.cancelled" })
        val close = events.single { it.event == "share.closed" }
        assertEquals(failed.diagnosticOpId, close.opId)
        assertEquals("DIAGNOSTICS", close.fields["reason"])
    }

    @Test
    fun newWindowKeepsTheForegroundUploadUntilTheLastOwnerIsCleared() = runBlocking {
        val store = ViewModelStore()
        fun attachWindow(): ShareSession {
            val factory = viewModelFactory {
                initializer { ShareViewModel { session(ShareTarget.Direct(b.id), files) } }
            }
            return checkNotNull(ViewModelProvider.create(store, factory)[ShareViewModel::class].session)
        }
        val original = attachWindow()
        yield()
        val upload = original.state.value as ShareSheetState.Sending
        assertTrue(upload.phase is ShareSendPhase.Uploading)
        assertSame(original, attachWindow())
        assertSame(upload, attachWindow().state.value)
        yield()
        assertEquals(listOf(b.id), transport.uploaded)
        assertEquals(0, transport.cancelCount)
        store.clear()
        assertEquals(1, transport.cancelCount)
        assertTrue(original.state.value is ShareSessionState.Closed)
    }

    @Test
    fun processRestorePreservesPickedPeerAndUnconfirmedRetryWithoutReplayingIt() = runBlocking {
        transport.textError = ProtocolException.UnconfirmedClipboardWrite(
            ProtocolException.UnconfirmedClipboardWrite.Operation.PUSH_TEXT,
            ProtocolException.UnconfirmedClipboardWrite.Phase.RESPONSE,
            ProtocolException.Timeout("private detail"),
        )
        val original = session()
        original.select(b)
        yield()
        original.retry()
        yield()
        val failed = original.state.value as ShareSheetState.Failed
        val encoded = original.checkpoint().encode()
        for (privateValue in listOf(text.text, b.secretKeyHex, b.name, "private detail")) {
            assertFalse(encoded.contains(privateValue))
        }
        devices.value = DeviceStoreState.Loading
        val restoring = session(start = original.saved())
        val savedAgain = restoring.saved()
        restoring.close(ShareCloseReason.DESTROYED)
        val restored = session(start = savedAgain)
        devices.value = DeviceStoreState.Failed
        yield()
        assertTrue(restored.state.value is ShareSheetState.DeviceLoadFailed)
        devices.value = DeviceStoreState.Ready(listOf(b, a))
        restored.retry()
        yield()
        val review = restored.state.value as ShareSheetState.Failed
        assertEquals(b, review.device)
        assertEquals(ShareFailure.Summary.Unconfirmed, review.failure)
        assertEquals(failed.diagnosticOpId, review.diagnosticOpId)
        assertEquals(2, transport.sent.size)
        transport.textError = null
        restored.retry()
        restored.retry()
        yield()
        assertEquals(listOf(b.id, b.id, b.id), transport.sent.map { it.first })
        assertEquals(3, transport.opIds.distinct().size)
        assertEquals(3, restored.checkpoint().attemptCount)
        assertEquals(ShareSessionState.Completed(b), restored.state.value)
    }

    @Test(timeout = 5000)
    fun snapshotBeforeDispatchAndMissingStateCannotAuthorizeASendAfterProcessDeath() = runBlocking {
        devices.value = DeviceStoreState.Loading
        val cold = session(ShareTarget.Direct(a.id))
        val early = cold.saved()
        devices.value = DeviceStoreState.Ready(listOf(a))
        cold.state.first { it is ShareSessionState.Completed }
        assertEquals(1, transport.sent.size)
        val missing = ShareCheckpoint.restore(null) { "missing" }
        val invalid = ShareCheckpoint.restore("{") { "bad" }
        for (checkpoint in listOf(early, missing, invalid)) {
            val restored = session(start = checkpoint)
            assertEquals(ShareSheetState.SelectDevice(listOf(a), PickerReason.ChooseDevice), restored.state.value)
            restored.retry()
        }
        yield()
        assertEquals(1, transport.sent.size)
        assertEquals(ShareSessionState.Completed(null), session(start = cold.saved()).state.value)
    }

    @Test
    fun restoringInFlightShortcutDoesNotRedirectOrAutoSendEvenWhenOneDeviceRemains() = runBlocking {
        transport.ready = CompletableDeferred()
        val original = session(ShareTarget.Direct(b.id))
        val saved = original.saved()
        original.close(ShareCloseReason.DESTROYED)
        transport.ready.complete(Unit)
        val review = session(start = saved)
        assertEquals(b, (review.state.value as ShareSheetState.Failed).device)
        devices.value = DeviceStoreState.Ready(listOf(a))
        val missing = session(start = saved)
        assertEquals(ShareSheetState.SelectDevice(listOf(a), PickerReason.TargetUnavailable), missing.state.value)
        review.switchDevice()
        val switched = session(start = review.saved())
        assertEquals(ShareSheetState.SelectDevice(listOf(a), PickerReason.ChooseDevice), switched.state.value)
        yield()
        assertTrue(transport.sent.isEmpty())
        switched.select(a)
        yield()
        assertEquals(listOf(a.id to text.text), transport.sent)
    }

    @Test
    fun restoringUnfinishedFilesRequiresExplicitResendAndHandoffIsTerminal() = runBlocking {
        devices.value = DeviceStoreState.Ready(listOf(a))
        val original = session(payload = files)
        yield()
        val saved = original.saved()
        original.close(ShareCloseReason.DESTROYED)
        val restored = session(payload = files, start = saved)
        yield()
        assertEquals(ShareFailure.Summary.Unconfirmed, (restored.state.value as ShareSheetState.Failed).failure)
        assertEquals(listOf(a.id), transport.uploaded)
        restored.retry()
        yield()
        assertTrue(restored.handoff { _, _, _ -> true })
        devices.value = DeviceStoreState.Loading
        val closed = session(payload = files, start = restored.saved())
        assertEquals(ShareSessionState.Completed(null), closed.state.value)
        assertEquals(listOf(a.id, a.id), transport.uploaded)
        assertEquals(1, transport.cancelCount)
    }

    @Test
    fun restoringCaptionFailureNeverOffersTheFilesAgainEvenIfTheRecipientDisappears() = runBlocking {
        transport.failText = true
        transport.outcome.complete(success(b))
        val original = session(ShareTarget.Direct(b.id), files)
        yield()
        val saved = original.saved()
        val restored = session(payload = files, start = saved)
        assertTrue(restored.state.value is ShareSheetState.CompanionTextFailed)
        devices.value = DeviceStoreState.Ready(listOf(a))
        restored.retry()
        for (checkpoint in listOf(saved, restored.saved())) {
            val missing = session(payload = files, start = checkpoint)
            assertTrue(missing.state.value is ShareSheetState.CompanionTargetUnavailable)
            missing.retry()
            missing.switchDevice()
            missing.select(a)
        }
        devices.value = DeviceStoreState.Ready(listOf(b))
        transport.failText = false
        session(payload = files, start = saved).retry()
        yield()
        assertEquals(listOf(b.id), transport.uploaded)
        assertEquals(listOf(b.id to "caption", b.id to "caption"), transport.sent)
    }

    private fun success(device: DeviceProfile) = TransferOutcome.Success(
        deviceId = device.id,
        deviceName = device.name,
        direction = TransferDirection.UPLOAD,
        completed = CompletedTransfer.Uploaded(
            UploadResult(1, 1, 0, 1, 1, 1, 1, 0, ConnectionMode.DIRECT, true),
        ),
    )

    private class FakeTransport : ShareTransport {
        val used = mutableListOf<String>()
        val sent = mutableListOf<Pair<String, String>>()
        val uploaded = mutableListOf<String>()
        val opIds = mutableListOf<String?>()
        var ready = CompletableDeferred(Unit)
        val outcome = CompletableDeferred<TransferOutcome>()
        var cancelCount = 0
        var failText = false
        var textError: Exception? = null

        override fun reportDeviceUsed(deviceId: String) {
            used.add(deviceId)
        }

        override suspend fun awaitReady(device: DeviceProfile) = ready.await()

        override suspend fun sendText(deviceId: String, text: String) {
            sent.add(deviceId to text)
            opIds.add(currentDiagnosticOpId())
            textError?.let { throw it }
            if (failText) throw IOException("offline")
        }

        override fun upload(deviceId: String, files: SharedPayload.Files, operation: DiagnosticOperationContext): TransferHandle {
            uploaded.add(deviceId)
            return TransferHandle(TransferId("upload-id"), { cancelCount++ }, outcome)
        }
    }
}
