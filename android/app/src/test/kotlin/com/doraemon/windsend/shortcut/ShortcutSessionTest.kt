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
import com.doraemon.windsend.platform.LocalClipboardContent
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
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ShortcutSessionTest {
    private val desktop = DeviceProfile("id", "Desktop", "127.0.0.1", secretKeyHex = "key", trustedCertificatePem = "cert")
    private val other = desktop.copy(id = "other", name = "Home")
    private val diagnostics = DiagnosticRecorder()
    private val devices = MutableStateFlow<DeviceStoreState>(DeviceStoreState.Ready(listOf(desktop)))
    private val automatic = ClipboardShortcut(TransferDirection.UPLOAD, ShortcutTarget.Automatic)
    private val direct = ClipboardShortcut(TransferDirection.DOWNLOAD, ShortcutTarget.Device(desktop.id))
    private val actions = mutableListOf<Pair<TransferDirection, ClipboardRequest>>()
    private val routed = mutableListOf<TransferId>()
    private val pushes = mutableListOf<LocalClipboardContent>()
    private val backgroundResults = mutableListOf<AppCompletion.Clipboard>()
    private var local = LocalClipboardContent.Text("original")
    private val remembered = mutableListOf<String>()
    private var reads = 0
    private var protected = 0
    private var now = 10L
    private var accepted = false
    private val outcome = CompletableDeferred<TransferOutcome>()
    private var cancelled = false
    private val handle = TransferHandle(TransferId("files"), { cancelled = true }, outcome)
    private val owner = OwnedTransfer(handle) { routed += handle.transferId }
    private var backgroundVisible = false

    private fun CoroutineScope.session(
        shortcut: ClipboardShortcut = automatic,
        soleId: String? = desktop.id,
        reload: suspend () -> Unit = { error("Unexpected reload") },
        readClipboard: suspend () -> LocalClipboardContent = { reads++; local },
        result: suspend () -> ClipboardActionResult = { ClipboardActionResult.Pushed },
    ) = ShortcutSession(
        scope = this,
        shortcut = shortcut,
        confirmedSoleDeviceId = soleId,
        rememberSoleDevice = { remembered += it },
        devices = devices,
        reload = reload,
        readClipboard = readClipboard,
        execute = { request, action ->
            assertNotNull(currentDiagnosticOpId())
            if (action is ShortcutAction.Push) pushes += action.content
            val direction = if (action == ShortcutAction.Fetch) TransferDirection.DOWNLOAD else TransferDirection.UPLOAD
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
            listOf(ShortcutTarget.Automatic, ShortcutTarget.Choose, ShortcutTarget.Device("a:b"), ShortcutTarget.Device("a"))
                .map { ClipboardShortcut(direction, it) }
        }
        assertEquals(shortcuts.size, shortcuts.map { it.id }.toSet().size)
        shortcuts.forEach { assertEquals(it, ClipboardShortcut.parse(it.id)) }
        listOf(null, "device:id", automatic.id + ":", direct.id.substringBefore(':') + ":  ").forEach {
            assertEquals(null, ClipboardShortcut.parse(it))
        }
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
    fun addingAPeerBeforeFocusRequiresSelectionWithoutReadingClipboard() = runTest {
        val session = session()
        yield()
        devices.value = DeviceStoreState.Ready(listOf(desktop, other))
        session.focusChanged(true)
        yield()
        assertEquals(ShortcutState.Choose(listOf(desktop, other)), session.state.value)
        assertEquals(0, reads)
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
        assertEquals(ShortcutRetry.FETCH, failure.retry)
        assertFalse(failure.canSendCurrent)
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
        session.close()
        assertEquals(HandoffResult.NOT_RUNNING, session.handoff(HandoffTrigger.USER_REQUEST))
        yield()
        assertTransferHandoff(session, "transfer")
        assertFalse(cancelled)
        assertEquals(listOf(handle.transferId), routed)
        assertEquals(ShortcutState.Background, session.state.value)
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
        session.close()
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
    fun alreadyCompletedTransferShowsFailureAndRetryPreservesOriginalClipboard() = runTest {
        val failed = TransferOutcome.Failed(desktop.id, desktop.name, TransferDirection.UPLOAD)
        outcome.complete(failed)
        val session = session {
            if (actions.size == 1) ClipboardActionResult.Transfer(owner) else ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertEquals(ClipboardOutcome.TransferFailed(failed), failure.result)
        assertEquals(ShortcutRetry.ORIGINAL_TEXT, failure.retry)
        local = LocalClipboardContent.Text("replacement")
        now++
        session.retry()
        yield()
        assertEquals(1, reads)
        assertEquals(List(2) { LocalClipboardContent.Text("original") }, pushes)
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), session.state.value)
        assertEquals(listOf(10L, 11L), actions.map { it.second.requestedAtMillis })
        assertTrue(routed.isEmpty())
    }

    @Test
    fun retrySurvivesDeviceLoadFailuresWithoutReadingOrRedirecting() = runTest {
        val original = local
        var reloads = 0
        val session = session(reload = {
            if (++reloads == 1) throw IOException("unavailable")
            devices.value = DeviceStoreState.Ready(listOf(other, desktop))
        }) {
            if (pushes.size == 1) throw IOException("offline")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        local = LocalClipboardContent.Text("unrelated clip")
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
        assertEquals(1, reads)
        assertEquals(listOf(original, original), pushes)
        assertEquals(listOf(desktop.id, desktop.id), actions.map { it.second.deviceId })
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.Pushed), session.state.value)
    }

    @Test
    fun failedSendCurrentReplacesTheRetryInputForEverySubsequentAttempt() = runTest {
        val first = local
        val replacement = LocalClipboardContent.Text("new private text")
        val session = session {
            if (pushes.size < 4) throw IOException("offline")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        local = replacement
        session.sendCurrent()
        yield()
        local = LocalClipboardContent.Text("unrelated clip")
        repeat(2) {
            val failure = session.state.value as ShortcutState.Finished
            assertEquals(ShortcutRetry.ORIGINAL_TEXT, failure.retry)
            assertTrue(failure.canSendCurrent)
            assertFalse(failure.toString().contains(replacement.text))
            session.retry()
            yield()
        }
        assertEquals(2, reads)
        assertEquals(listOf(first, replacement, replacement, replacement), pushes)
        val attempts = diagnostics.recentEvents().filter {
            it.event == "shortcut.resolve" && it.sessionId == session.sessionId
        }
        assertEquals(listOf("tap", "send_current", "retry", "retry"), attempts.map { it.fields["trigger"] })
        assertEquals(
            listOf("CURRENT_CLIPBOARD", "CURRENT_CLIPBOARD", "ORIGINAL_TEXT", "ORIGINAL_TEXT"),
            attempts.map { it.fields["input"] },
        )
        assertEquals(4, attempts.map { it.opId }.distinct().size)
        assertFalse(diagnostics.recentEvents().toString().contains(replacement.text))
    }

    @Test
    fun failedRereadCannotBringBackThePreviousPush() = runTest {
        val session = session(readClipboard = {
            if (++reads == 2) throw SecurityException("clipboard unavailable")
            local
        }) { throw IOException("offline") }
        session.focusChanged(true)
        yield()
        session.sendCurrent()
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertNull(failure.retry)
        assertTrue(failure.canSendCurrent)
        session.retry()
        yield()
        assertEquals(2, reads)
        assertEquals(listOf(local), pushes)
    }

    @Test
    fun revokedFileAccessNeverFallsBackToTheCurrentClipboard() = runTest {
        // The fake uploader rejects the entire batch before opening any URI.
        val files = LocalClipboardContent.Files(emptyList())
        val session = session(readClipboard = { if (++reads == 1) files else local }) {
            if (pushes.last() === files) throw SecurityException("access revoked")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        repeat(2) {
            val failure = session.state.value as ShortcutState.Finished
            assertEquals(ShortcutRetry.ORIGINAL_FILES, failure.retry)
            assertTrue(failure.canSendCurrent)
            assertSame(files, pushes.last())
            session.retry()
            yield()
        }
        assertEquals(1, reads)
        assertEquals(3, pushes.size)
        assertSame(files, pushes.last())
        session.sendCurrent()
        yield()
        assertEquals(2, reads)
        assertEquals(local, pushes.last())
    }

    @Test
    fun failedDownloadRetriesFetchWithoutReadingLocalClipboard() = runTest {
        outcome.complete(TransferOutcome.Failed(desktop.id, desktop.name, TransferDirection.DOWNLOAD))
        val session = session(direct) {
            if (actions.size == 1) ClipboardActionResult.Transfer(owner) else ClipboardReceipt.Empty
        }
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertEquals(ShortcutRetry.FETCH, failure.retry)
        assertFalse(failure.canSendCurrent)
        session.sendCurrent()
        now++
        session.retry()
        yield()
        assertEquals(0, reads)
        assertEquals(listOf(10L, 11L), actions.map { it.second.requestedAtMillis })
        assertTrue(actions.all { it.first == TransferDirection.DOWNLOAD && it.second.deviceId == desktop.id })
    }

    @Test
    fun emptyClipboardNeverOffersOrExecutesAPush() = runTest {
        val session = session(readClipboard = { LocalClipboardContent.Empty })
        session.focusChanged(true)
        yield()
        assertEquals(ShortcutState.Finished(desktop, ClipboardOutcome.EmptyLocal), session.state.value)
        session.retry()
        session.sendCurrent()
        yield()
        assertTrue(actions.isEmpty())
    }

    @Test
    fun preservedNewerClipboardIsNeitherSuccessNorAutomaticRedownload() = runTest {
        val session = session(direct) {
            ClipboardReceipt.Received(RemoteClip.Text("remote"), ClipboardWriteResult.NEWER_CLIP)
        }
        session.focusChanged(true)
        yield()
        val completed = session.state.value as ShortcutState.Finished
        assertNull(completed.retry)
        assertFalse(completed.canSendCurrent)
        assertNotNull(completed.copySource)
        session.retry()
        yield()
        assertEquals(1, actions.size)
    }

    @Test
    fun automaticNeverGrantsUnattendedAccessToANewSolePeer() {
        val snapshot = DeviceStoreState.Ready(listOf(other))
        val choose = ShortcutState.Choose(listOf(other))
        assertEquals(choose, ShortcutTarget.Automatic.resolve(snapshot, desktop.id))
        assertEquals(choose, ShortcutTarget.Automatic.resolve(snapshot, null))
        assertEquals(choose, ShortcutTarget.Choose.resolve(snapshot, other.id))
        assertEquals(ShortcutState.Resolved(other), ShortcutTarget.Automatic.resolve(snapshot, other.id))
    }

    @Test
    fun onlyAnExplicitChoiceOfTheCurrentSoleDeviceCanBindAnAutomaticShortcut() = runTest {
        suspend fun pick(target: ShortcutTarget, policy: SelectionPolicy, change: Boolean = false) {
            devices.value = DeviceStoreState.Ready(listOf(desktop))
            val session = session(automatic.copy(target = target), soleId = null)
            session.focusChanged(true)
            yield()
            if (change) devices.value = DeviceStoreState.Ready(listOf(desktop, other))
            session.select(desktop.id, policy)
            yield()
        }
        pick(ShortcutTarget.Automatic, SelectionPolicy.ONCE)
        pick(ShortcutTarget.Choose, SelectionPolicy.WHEN_SOLE)
        pick(ShortcutTarget.Automatic, SelectionPolicy.WHEN_SOLE, change = true)
        assertTrue(remembered.isEmpty())
        pick(ShortcutTarget.Automatic, SelectionPolicy.WHEN_SOLE)
        assertEquals(listOf(desktop.id), remembered)
        assertEquals(4, actions.size)
    }

    @Test
    fun failedReadCannotRetryTheOriginalButCanSendCurrentOnExplicitRequest() = runTest {
        val session = session(readClipboard = {
            if (++reads == 1) throw SecurityException("unavailable")
            local
        })
        session.focusChanged(true)
        yield()
        val failure = session.state.value as ShortcutState.Finished
        assertNull(failure.retry)
        assertTrue(failure.canSendCurrent)
        session.retry()
        yield()
        assertEquals(1, reads)
        assertTrue(pushes.isEmpty())
        session.sendCurrent()
        yield()
        assertEquals(2, reads)
        assertEquals(listOf(local), pushes)
        val success = session.state.value as ShortcutState.Finished
        assertNull(success.retry)
        assertFalse(success.canSendCurrent)
        session.sendCurrent()
        session.retry()
        yield()
        assertEquals(1, actions.size)
    }

    @Test
    fun sendingCurrentIsExplicitAndRetainsTheRecipient() = runTest {
        val session = session {
            if (pushes.size == 1) throw IOException("offline")
            ClipboardActionResult.Pushed
        }
        session.focusChanged(true)
        yield()
        local = LocalClipboardContent.Text("replacement")
        devices.value = DeviceStoreState.Ready(listOf(other, desktop))
        session.sendCurrent()
        yield()
        assertEquals(listOf(LocalClipboardContent.Text("original"), local), pushes)
        assertEquals(listOf(desktop.id, desktop.id), actions.map { it.second.deviceId })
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
        session.close()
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
            session.close()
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
        session.close()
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
        session.sendCurrent()
        yield()
        assertEquals(ShortcutState.Background, session.state.value)
        assertEquals(2, actions.size)
        assertEquals(1, reads)
        assertEquals(retry.opId, backgroundResults.single().opId)
        assertEquals(retry.opId, diagnostics.recentEvents().single { it.event == "shortcut.background" }.opId)
    }

    @Test
    fun backgroundFailureKeepsTheRequestedDirectionPeerAndOriginalTrace() = runTest {
        for (shortcut in listOf(automatic, direct)) {
            val reply = CompletableDeferred<ClipboardActionResult>()
            var startedOpId: String? = null
            val session = session(shortcut) {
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
            assertEquals(shortcut.direction, error.direction)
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
