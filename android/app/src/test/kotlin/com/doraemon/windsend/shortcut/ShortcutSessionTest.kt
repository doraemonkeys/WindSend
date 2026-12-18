package com.doraemon.windsend.shortcut

import com.doraemon.windsend.clipboard.ClipboardActionResult
import com.doraemon.windsend.clipboard.ClipboardOutcome
import com.doraemon.windsend.clipboard.ClipboardReceipt
import com.doraemon.windsend.clipboard.ClipboardRequest
import com.doraemon.windsend.clipboard.CopySource
import com.doraemon.windsend.clipboard.localCopySource
import com.doraemon.windsend.data.DeviceStoreState
import com.doraemon.windsend.diagnostics.DiagnosticErrorKind
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.currentDiagnosticOpId
import com.doraemon.windsend.feedback.AppCompletion
import com.doraemon.windsend.platform.ClipboardWriteResult
import com.doraemon.windsend.platform.OperationFailure
import com.doraemon.windsend.platform.RemoteClip
import com.doraemon.windsend.protocol.device.DeviceProfile
import com.doraemon.windsend.transfer.ClipboardRequestRegistration
import com.doraemon.windsend.transfer.OwnedTransfer
import com.doraemon.windsend.transfer.TransferDirection
import com.doraemon.windsend.transfer.TransferHandle
import com.doraemon.windsend.transfer.TransferId
import com.doraemon.windsend.transfer.TransferOutcome
import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutSessionTest {
    private val desktop = DeviceProfile("id", "Desktop", "127.0.0.1", secretKeyHex = "key", trustedCertificatePem = "cert")
    private val other = desktop.copy(id = "other", name = "Home")
    private val diagnostics = DiagnosticRecorder()
    private val devices = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Ready(listOf(desktop)))
    private val automatic = ShortcutLaunch.Launcher(ClipboardShortcut(TransferDirection.UPLOAD, ShortcutTarget.Automatic))
    private val direct = ShortcutLaunch.Launcher(ClipboardShortcut(TransferDirection.DOWNLOAD, ShortcutTarget.Device(desktop.id)))
    private val actions = mutableListOf<Pair<TransferDirection, ClipboardRequest>>()
    private val routed = mutableListOf<TransferId>()
    private val backgroundResults = mutableListOf<AppCompletion.Clipboard>()
    private var protected = 0
    private var now = 10L
    private var accepted = false
    private val outcome = CompletableDeferred<TransferOutcome>()
    private var cancelled = false
    private val handle = TransferHandle(TransferId("files"), { cancelled = true }, outcome)
    private val owner = OwnedTransfer(handle) { routed += handle.transferId }
    private var backgroundVisible = false

    private fun CoroutineScope.session(
        launch: ShortcutLaunch = automatic,
        reload: suspend () -> Unit = { error("Unexpected reload") },
        result: suspend () -> ClipboardActionResult = { ClipboardActionResult.Pushed },
    ) = ShortcutSession(
        scope = this,
        launch = launch,
        devices = devices,
        reload = reload,
        execute = { direction, request ->
            assertNotNull(currentDiagnosticOpId())
            actions += direction to request
            result()
        },
        promote = { id -> assertEquals(handle.transferId, id); accepted },
        registerRequest = { _, job, _ ->
            ClipboardRequestRegistration(
                protect = { assertTrue(job.isActive); protected++; accepted },
                showInBackground = { backgroundVisible = true },
                release = { backgroundVisible = false },
            )
        },
        reportBackground = { backgroundResults += it },
        diagnostics = diagnostics,
        nowMillis = { now },
    )

    @Test
    fun launcherIdsAreDisjointAndMalformedTargetsNeverBecomeAutomatic() {
        val shortcuts = TransferDirection.entries.flatMap { direction ->
            listOf(ShortcutTarget.Automatic, ShortcutTarget.Device("a:b"), ShortcutTarget.Device("a"))
                .map { ClipboardShortcut(direction, it) }
        }
        assertEquals(shortcuts.size, shortcuts.map { it.id }.toSet().size)
        shortcuts.forEach { assertEquals(it, ClipboardShortcut.parse(it.id)) }
        listOf(null, "device:id", automatic.shortcut.id + ":", direct.shortcut.id.substringBefore(':') + ":  ").forEach {
            assertEquals(null, ClipboardShortcut.parse(it))
        }
    }

    @Test
    fun automaticExecutesImmediatelyForAnySinglePairedDevice() {
        assertEquals(ShortcutState.NoDevices, ShortcutTarget.Automatic.resolve(DeviceStoreState.Ready(emptyList())))
        assertEquals(ShortcutState.Resolved(other), ShortcutTarget.Automatic.resolve(DeviceStoreState.Ready(listOf(other))))
        assertEquals(
            ShortcutState.Choose(listOf(desktop, other)),
            ShortcutTarget.Automatic.resolve(DeviceStoreState.Ready(listOf(desktop, other))),
        )
    }

    @Test
    fun tileClickIdentifiesOnlyTheFirstAttemptEvenAfterSelectionAndRetry() = runTest {
        devices.value = DeviceStoreState.Ready(listOf(desktop, other))
        val click = ShortcutLaunch.TileClick(TransferDirection.UPLOAD, "click-1")
        val session = session(click) {
            if (actions.size == 1) throw IOException("offline")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        session.select(desktop.id)
        yield()
        session.retry()
        yield()

        val events = diagnostics.recentEvents().filter { it.sessionId == session.sessionId }
        val attempts = events.filter { it.event == "shortcut.resolve" }
        assertEquals(listOf("tap", "selection", "retry"), attempts.map { it.fields["trigger"] })
        assertTrue(attempts.all { it.fields["source"] == "quick_settings_tile" })
        assertEquals(click.clickOpId, session.launchOpId)
        assertEquals(click.clickOpId, attempts.first().opId)
        assertEquals(3, attempts.map { checkNotNull(it.opId) }.distinct().size)
        assertEquals(click.clickOpId, events.single { it.event == "shortcut.waiting" }.opId)
        assertEquals(attempts[1].opId, events.single { it.event == "shortcut.failed" }.opId)
        assertEquals(attempts[2].opId, events.single { it.event == "shortcut.finished" }.opId)
    }

    @Test
    fun repeatedTileTapsAndLauncherStartIndependentTraces() = runTest {
        val clicks = listOf("first", "second").map { ShortcutLaunch.TileClick(TransferDirection.UPLOAD, it) }
        val sessions = (clicks + automatic).map { launch ->
            session(launch).also { it.focusChanged(true) }
        }
        yield()
        val attempts = diagnostics.recentEvents().filter { it.event == "shortcut.resolve" }
        assertEquals(clicks.map { it.clickOpId }, attempts.take(clicks.size).map { it.opId })
        assertEquals("launcher_shortcut", attempts.last().fields["source"])
        assertEquals(sessions.map { it.launchOpId }, attempts.map { it.opId })
        assertEquals(sessions.map { it.sessionId }, attempts.map { it.sessionId })
        assertEquals(3, attempts.map { it.opId }.distinct().size)
        assertEquals(3, attempts.map { it.sessionId }.distinct().size)
        assertTrue(attempts.all { it.opId != it.sessionId })
    }

    @Test
    fun coldLaunchWaitsForBothHydrationAndFocusAndUsesOriginalTapTimeOnce() = runTest {
        devices.value = DeviceStoreState.Loading
        val session = session()
        yield()
        assertEquals(ShortcutState.Opening, session.state.value)
        now++
        devices.value = DeviceStoreState.Ready(listOf(desktop))
        yield()
        assertTrue(actions.isEmpty())
        session.focusChanged(true)
        yield()
        session.focusChanged(false)
        session.focusChanged(true)
        session.retry()
        yield()
        assertEquals(listOf(TransferDirection.UPLOAD to ClipboardRequest("id", 10L)), actions)
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), session.state.value)
    }

    @Test
    fun addingAPeerBeforeFocusRequiresSelectionWithoutExecuting() = runTest {
        val session = session()
        yield()
        devices.value = DeviceStoreState.Ready(listOf(desktop, other))
        session.focusChanged(true)
        yield()
        assertEquals(ShortcutState.Choose(listOf(desktop, other)), session.state.value)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun multipleDevicesRequireAnExplicitSelectionAndRejectStaleClicks() = runTest {
        devices.value = DeviceStoreState.Ready(listOf(other, desktop))
        val session = session()
        session.focusChanged(true)
        yield()
        assertTrue(session.state.value is ShortcutState.Choose)
        assertTrue(actions.isEmpty())
        now = 100L
        session.select("unknown")
        session.select(other.id)
        session.select(desktop.id)
        yield()
        assertEquals(listOf(TransferDirection.UPLOAD to ClipboardRequest(other.id, 100L)), actions)
    }

    @Test
    fun pinnedDeviceSurvivesRenameAndRetryNeverRedirectsToRemainingPeer() = runTest {
        val renamed = desktop.copy(name = "Laptop")
        devices.value = DeviceStoreState.Ready(listOf(other, renamed))
        val session = session(direct) { throw IOException("unreachable") }
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertEquals(renamed, failure.device)
        assertTrue(failure.canRetry)
        devices.value = DeviceStoreState.Ready(listOf(other))
        session.retry()
        yield()
        assertEquals(ShortcutState.Removed, session.state.value)
        assertEquals(listOf(TransferDirection.DOWNLOAD to ClipboardRequest(desktop.id, 10L)), actions)
    }

    @Test
    fun loadFailureIsRetryableAndEmptyIsNotAnInvitationToSend() = runTest {
        devices.value = DeviceStoreState.Failed
        val session = session(reload = { devices.value = DeviceStoreState.Ready(emptyList()) })
        session.focusChanged(true)
        yield()
        assertEquals(ShortcutState.LoadFailed, session.state.value)
        session.retry()
        yield()
        assertEquals(ShortcutState.NoDevices, session.state.value)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun reloadAfterSelectionCannotSubstituteAnotherDevice() = runTest {
        devices.value = DeviceStoreState.Ready(listOf(desktop, other))
        val session = session(reload = { devices.value = DeviceStoreState.Ready(listOf(other)) })
        session.focusChanged(true)
        yield()
        devices.value = DeviceStoreState.Failed
        session.select(desktop.id)
        yield()
        session.retry()
        yield()
        assertEquals(ShortcutState.Removed, session.state.value)
        assertTrue(actions.isEmpty())
    }

    private fun assertTransferHandoff(session: ShortcutSession, phase: String) {
        val events = diagnostics.recentEvents().filter { it.sessionId == session.sessionId }
        val accepted = events.single { it.event == "shortcut.background" && it.fields["result"] == "PROTECTED" }
        assertEquals(phase, accepted.fields["phase"])
        val handedOff = events.single { it.event == "shortcut.handed_off" }
        assertEquals(accepted.opId, handedOff.opId)
        assertEquals(handle.transferId.value, handedOff.fields["transferId"])
        assertFalse(events.any { it.event == "shortcut.cancelled" })
    }

    @Test
    fun rejectedBackgroundHandoffKeepsOwnershipAndAcceptedHandoffRoutesOnlyOnce() = runTest {
        val session = session { ClipboardActionResult.Transfer(owner) }
        session.focusChanged(true)
        yield()
        assertEquals(HandoffResult.KEEP_OPEN, session.handoff(HandoffTrigger.USER_REQUEST))
        assertEquals(ShortcutState.Transferring(desktop, owner), session.state.value)
        assertTrue(routed.isEmpty())
        accepted = true
        assertEquals(HandoffResult.PROTECTED, session.handoff(HandoffTrigger.USER_REQUEST))
        session.releaseWindow()
        assertEquals(HandoffResult.NOT_RUNNING, session.handoff(HandoffTrigger.USER_REQUEST))
        yield()
        assertTransferHandoff(session, "transfer")
        assertFalse(cancelled)
        assertEquals(listOf(handle.transferId), routed)
        assertEquals(ShortcutState.Background, session.state.value)
    }

    @Test
    fun removingAWindowDuringDeviceLoadingCannotTriggerAnAutomaticPushLater() = runTest {
        devices.value = DeviceStoreState.Loading
        val session = session()
        session.focusChanged(true)
        yield()
        assertEquals(HandoffResult.NOT_RUNNING, session.releaseWindow())
        devices.value = DeviceStoreState.Ready(listOf(desktop))
        session.focusChanged(true)
        yield()
        assertEquals(ShortcutState.Closed, session.state.value)
        assertTrue(actions.isEmpty())
    }

    @Test
    fun windowRemovalHandsAnActiveFileToTheApplicationExactlyOnce() = runTest {
        accepted = true
        val session = session { ClipboardActionResult.Transfer(owner) }
        session.focusChanged(true)
        yield()
        assertEquals(HandoffResult.PROTECTED, session.releaseWindow())
        assertEquals(HandoffResult.NOT_RUNNING, session.releaseWindow())
        session.cancel()
        yield()
        assertFalse(cancelled)
        assertEquals(ShortcutState.Background, session.state.value)
        assertEquals(listOf(handle.transferId), routed)
        assertTransferHandoff(session, "transfer")
        val event = diagnostics.recentEvents().single { it.event == "shortcut.background" }
        assertEquals("WINDOW_CLEARED", event.fields["trigger"])
    }

    @Test
    fun forcedRemovalStillRoutesALateFileWhenServiceProtectionFails() = runTest {
        val reply = CompletableDeferred<ClipboardActionResult>()
        val session = session(direct) { reply.await() }
        session.focusChanged(true)
        yield()
        assertEquals(HandoffResult.UNPROTECTED, session.releaseWindow())
        assertTrue(backgroundVisible)
        reply.complete(ClipboardActionResult.Transfer(owner))
        yield()
        assertFalse(backgroundVisible)
        assertFalse(cancelled)
        assertEquals(listOf(handle.transferId), routed)
        assertTrue(backgroundResults.isEmpty())
    }

    @Test
    fun replacingAPendingTextPushDoesNotDropOrRepeatEitherTap() = runTest {
        val firstReply = CompletableDeferred<ClipboardActionResult>()
        val first = session { firstReply.await() }
        first.focusChanged(true)
        yield()
        accepted = true
        assertEquals(HandoffResult.PROTECTED, first.releaseWindow())
        now++
        val second = session()
        second.focusChanged(true)
        yield()
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), second.state.value)
        second.releaseWindow()
        firstReply.complete(ClipboardActionResult.Pushed)
        yield()
        assertEquals(listOf(10L, 11L), actions.map { it.second.requestedAtMillis })
        assertEquals(ClipboardOutcome.Pushed, backgroundResults.single().result)
        assertEquals(ShortcutState.Background, first.state.value)
        assertEquals(ShortcutState.Closed, second.state.value)
    }

    @Test
    fun aCancelledBackgroundRequestIsStillCancelledWhenNoTransferWasReleased() = runTest {
        val reply = CompletableDeferred<ClipboardActionResult>()
        val session = session { reply.await() }
        session.focusChanged(true)
        yield()
        accepted = true
        assertEquals(HandoffResult.PROTECTED, session.handoff(HandoffTrigger.USER_REQUEST))
        reply.cancel()
        yield()
        val events = diagnostics.recentEvents().filter { it.sessionId == session.sessionId }
        assertEquals(1, events.count { it.event == "shortcut.cancelled" })
        assertFalse(events.any { it.event == "shortcut.handed_off" })
        assertTrue(routed.isEmpty())
        assertTrue(backgroundResults.isEmpty())
    }

    @Test
    fun cancellingStopsOnlyTheOwnedTransferAndDoesNotPostGlobalFeedback() = runTest {
        val session = session { ClipboardActionResult.Transfer(owner) }
        session.focusChanged(true)
        yield()
        session.cancel()
        assertEquals(HandoffResult.NOT_RUNNING, session.releaseWindow())
        assertTrue(cancelled)
        outcome.complete(TransferOutcome.Cancelled(desktop.id, desktop.name, TransferDirection.UPLOAD))
        yield()
        assertEquals(ShortcutState.Closed, session.state.value)
        assertTrue(routed.isEmpty())
        val events = diagnostics.recentEvents().filter { it.sessionId == session.sessionId }
        assertEquals(1, events.count { it.event == "shortcut.cancelled" })
        assertFalse(events.any { it.event == "shortcut.handed_off" })
    }

    @Test
    fun failedUploadRetriesCurrentClipboardAgainstTheSameDevice() = runTest {
        val failed = TransferOutcome.Failed(desktop.id, desktop.name, TransferDirection.UPLOAD)
        outcome.complete(failed)
        val session = session {
            if (actions.size == 1) ClipboardActionResult.Transfer(owner) else ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertEquals(ClipboardOutcome.TransferFailed(failed), failure.result)
        assertTrue(failure.canRetry)
        devices.value = DeviceStoreState.Ready(listOf(other, desktop))
        now++
        session.retry()
        yield()
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), session.state.value)
        assertEquals(listOf(desktop.id, desktop.id), actions.map { it.second.deviceId })
        assertEquals(listOf(10L, 11L), actions.map { it.second.requestedAtMillis })
        assertTrue(routed.isEmpty())
    }

    @Test
    fun retrySurvivesDeviceLoadFailuresWithoutRedirecting() = runTest {
        var reloads = 0
        val session = session(reload = {
            if (++reloads == 1) throw IOException("unavailable")
            devices.value = DeviceStoreState.Ready(listOf(other, desktop))
        }) {
            if (actions.size == 1) throw IOException("offline")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        devices.value = DeviceStoreState.Failed
        repeat(2) {
            session.retry()
            yield()
            assertEquals(ShortcutState.LoadFailed, session.state.value)
            assertEquals(1, actions.size)
        }
        session.retry()
        yield()
        assertEquals(2, reloads)
        assertEquals(listOf(desktop.id, desktop.id), actions.map { it.second.deviceId })
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), session.state.value)
    }

    @Test
    fun failedDownloadRetriesFetchAgainstTheSameDevice() = runTest {
        outcome.complete(TransferOutcome.Failed(desktop.id, desktop.name, TransferDirection.DOWNLOAD))
        val session = session(direct) {
            if (actions.size == 1) ClipboardActionResult.Transfer(owner) else ClipboardReceipt.Empty
        }
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertTrue(failure.canRetry)
        now++
        session.retry()
        yield()
        assertEquals(listOf(10L, 11L), actions.map { it.second.requestedAtMillis })
        assertTrue(actions.all { it.first == TransferDirection.DOWNLOAD && it.second.deviceId == desktop.id })
    }

    @Test
    fun emptyClipboardIsNotRetryable() = runTest {
        val session = session { ClipboardActionResult.EmptyLocal }
        session.focusChanged(true)
        yield()
        val finished = session.state.value as ShortcutState.Finished
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.EmptyLocal), finished)
        assertFalse(finished.canRetry)
        session.retry()
        yield()
        assertEquals(1, actions.size)
    }

    @Test
    fun preservedNewerClipboardIsNeitherSuccessNorAutomaticRedownload() = runTest {
        val session = session(direct) {
            ClipboardReceipt.Received(RemoteClip.Text("remote"), ClipboardWriteResult.NEWER_CLIP)
        }
        session.focusChanged(true)
        yield()
        val completed = session.state.value as ShortcutState.Finished
        assertFalse(completed.canRetry)
        assertNotNull(completed.copySource)
        session.retry()
        yield()
        assertEquals(1, actions.size)
    }

    @Test
    fun leavingWhileWaitingForThePeerProtectsAndRoutesALateDownloadExactlyOnce() = runTest {
        val reply = CompletableDeferred<ClipboardActionResult>()
        val session = session(direct) { reply.await() }
        session.focusChanged(true)
        yield()
        accepted = true
        assertEquals(HandoffResult.PROTECTED, session.handoff(HandoffTrigger.WINDOW_LEAVING))
        assertTrue(backgroundVisible)
        assertEquals(1, protected)
        session.releaseWindow()
        reply.complete(ClipboardActionResult.Transfer(owner))
        yield()
        assertFalse(backgroundVisible)
        assertTransferHandoff(session, "request")
        owner.releaseToApplication()
        assertEquals(listOf(handle.transferId), routed)
        assertTrue(backgroundResults.isEmpty())
        assertEquals(ShortcutState.Background, session.state.value)
    }

    @Test
    fun explicitCancellationDoesNotHandOffANonCooperativeLateTransfer() = runTest {
        lateinit var session: ShortcutSession
        session = session(direct) {
            session.cancel()
            session.releaseWindow()
            ClipboardActionResult.Transfer(owner)
        }
        session.focusChanged(true)
        yield()
        assertTrue(cancelled)
        assertTrue(routed.isEmpty())
        assertTrue(backgroundResults.isEmpty())
        assertEquals(ShortcutState.Closed, session.state.value)
    }

    @Test
    fun forcedLeaveStillReportsTextIfTheServiceIsRefused() = runTest {
        val reply = CompletableDeferred<ClipboardActionResult>()
        val session = session { reply.await() }
        session.focusChanged(true)
        yield()
        assertEquals(HandoffResult.KEEP_OPEN, session.handoff(HandoffTrigger.USER_REQUEST))
        assertTrue(session.state.value is ShortcutState.Running)
        assertFalse(backgroundVisible)
        assertEquals(HandoffResult.UNPROTECTED, session.handoff(HandoffTrigger.WINDOW_LEAVING))
        assertTrue(backgroundVisible)
        session.releaseWindow()
        reply.complete(ClipboardActionResult.Pushed)
        yield()
        assertEquals(ClipboardOutcome.Pushed, backgroundResults.single().result)
        assertEquals(ShortcutState.Background, session.state.value)
    }

    @Test
    fun foregroundAndHandedOffReceiptsRecordTheDestinationWithoutThePayload() = runTest {
        for (background in listOf(false, true)) {
            val reply = CompletableDeferred<ClipboardActionResult>()
            val session = session(direct) { reply.await() }
            session.focusChanged(true)
            yield()
            if (background) session.handoff(HandoffTrigger.WINDOW_LEAVING)
            reply.complete(ClipboardReceipt.Received(RemoteClip.Text("private reply"), ClipboardWriteResult.NEWER_CLIP))
            yield()
            val event = diagnostics.recentEvents().single { it.sessionId == session.sessionId && it.event == "shortcut.finished" }
            assertEquals(if (background) "application" else "shortcut", event.fields["destination"])
            assertEquals("received", event.fields["outcome"])
            assertEquals("NEWER_CLIP", event.fields["localWriteResult"])
            assertFalse(event.fields.toString().contains("private reply"))
            if (background) {
                assertEquals(backgroundResults.single().opId, event.opId)
                assertEquals(ShortcutState.Background, session.state.value)
            } else {
                assertTrue(backgroundResults.isEmpty())
                assertTrue(session.state.value is ShortcutState.Finished)
            }
        }
    }

    @Test
    fun backgroundHandoffReportsTheRetryAttemptAndRetiresItsControls() = runTest {
        val reply = CompletableDeferred<ClipboardActionResult>()
        val session = session {
            if (actions.size == 1) throw IOException("offline")
            reply.await()
        }
        session.focusChanged(true)
        yield()
        session.retry()
        yield()
        val retry = diagnostics.recentEvents().single { it.fields["trigger"] == "retry" }
        session.handoff(HandoffTrigger.WINDOW_LEAVING)
        reply.completeExceptionally(SocketTimeoutException())
        yield()
        session.retry()
        yield()
        assertEquals(ShortcutState.Background, session.state.value)
        assertEquals(2, actions.size)
        assertEquals(retry.opId, backgroundResults.single().opId)
        assertEquals(retry.opId, diagnostics.recentEvents().single { it.event == "shortcut.background" }.opId)
    }

    @Test
    fun backgroundFailureKeepsTheRequestedDirectionPeerAndOriginalTrace() = runTest {
        for (launch in listOf(automatic, direct)) {
            val reply = CompletableDeferred<ClipboardActionResult>()
            var startedOpId: String? = null
            val session = session(launch) {
                startedOpId = currentDiagnosticOpId()
                reply.await()
            }
            session.focusChanged(true)
            yield()
            session.handoff(HandoffTrigger.WINDOW_LEAVING)
            reply.completeExceptionally(SocketTimeoutException())
            yield()
            val completion = backgroundResults.single()
            val error = completion.result as ClipboardOutcome.Error
            assertEquals(startedOpId, completion.opId)
            assertEquals(desktop.name, completion.peer)
            assertEquals(launch.shortcut.direction, error.direction)
            assertEquals(OperationFailure.Classified(DiagnosticErrorKind.TIMEOUT), error.reason)
            backgroundResults.clear()
        }
    }

    @Test
    fun localRecoveryDoesNotFetchAgain() = runTest {
        val session = session(direct) {
            ClipboardReceipt.Received(RemoteClip.Text("remote"), ClipboardWriteResult.NEWER_CLIP)
        }
        session.focusChanged(true)
        yield()
        now++
        session.copySaved { source, at ->
            assertEquals(11L, at)
            assertEquals(CopySource.ReceivedClip(RemoteClip.Text("remote")), source)
            ClipboardOutcome.Reply(ClipboardReceipt.Received(RemoteClip.Text("remote"), ClipboardWriteResult.WRITTEN))
        }
        yield()
        val result = (session.state.value as ShortcutState.Finished).result
        assertNull(result.localCopySource)
        val receipt = (result as ClipboardOutcome.Reply).receipt as ClipboardReceipt.Delivery
        assertEquals(ClipboardWriteResult.WRITTEN, receipt.write)
        assertEquals(1, actions.size)
    }
}
