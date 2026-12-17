package com.doraemon.windsend.ui.backup

import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupArchive
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.BackupService
import com.doraemon.windsend.backup.BackupTooLarge
import com.doraemon.windsend.backup.InvalidBackup
import com.doraemon.windsend.backup.RestorePlan
import com.doraemon.windsend.backup.RestoreResult
import com.doraemon.windsend.backup.RestoreSelection
import com.doraemon.windsend.backup.UnlockFailed
import com.doraemon.windsend.backup.UnsupportedBackup
import com.doraemon.windsend.data.DevicesChanged
import com.doraemon.windsend.diagnostics.DiagnosticLevel
import com.doraemon.windsend.diagnostics.DiagnosticRecorder
import com.doraemon.windsend.diagnostics.DiagnosticStage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal data class BackupError(
    @param:StringRes val messageRes: Int,
    val opId: String?,
)

// Active multi-step states own the correlation opId so returning to Start can never leak a stale
// ID into a subsequent picker launch or unrelated operation.
internal sealed interface BackupStep {
    data object Start : BackupStep
    class Save(val bytes: ByteArray, val opId: String) : BackupStep
    class Unlock(val archive: BackupArchive.Locked, val opId: String) : BackupStep
    class Review(
        val contents: BackupContents,
        val encrypted: Boolean,
        val opId: String,
    ) : BackupStep {
        var selection by mutableStateOf(RestoreSelection(contents))
    }
}

internal enum class RestoreWarning {
    LOCALE_REFRESH_FAILED,
    PARTIAL_COMMIT,
}

internal sealed interface BackupNotice {
    data object Exported : BackupNotice
    class Restored(
        plan: RestorePlan,
        val warning: RestoreWarning? = null,
        val opId: String? = null,
    ) : BackupNotice {
        val added = plan.added
        val updated = plan.updated.size
        val skipped = plan.skipped
        val settingsRestored = plan.settings != null && warning != RestoreWarning.PARTIAL_COMMIT
        val isWarning: Boolean get() = warning != null
    }
}

private data class StepTransition(
    val step: BackupStep,
    val notice: BackupNotice? = null,
)

// Retained across Activity recreation, never serialized to the system's saved state bundle.
internal class BackupSession(
    private val service: BackupService,
    private val diagnostics: DiagnosticRecorder,
    mainDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val cryptoDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    private val scope = CoroutineScope(SupervisorJob() + mainDispatcher)
    private var savePickerLaunchedFor: BackupStep.Save? = null
    private var routeForeground: Boolean = true
    private var discardedLaunchedSavePickers: Int = 0
    var step by mutableStateOf<BackupStep>(BackupStep.Start)
        private set
    var notice by mutableStateOf<BackupNotice?>(null)
        private set
    var progress by mutableStateOf<Int?>(null)
        private set
    var error by mutableStateOf<BackupError?>(null)
        private set

    // Keep draft form state in retained memory so picker cancellation, write failures, wrong
    // passwords, or screen rotation never force the user to re-enter toggles and passphrases.
    private var explicitIncludeDevices by mutableStateOf<Boolean?>(null)
    var includeSettings by mutableStateOf(true)
        private set
    var encrypt by mutableStateOf(true)
        private set
    var exportPassword by mutableStateOf("")
        private set
    var exportConfirmation by mutableStateOf("")
        private set
    var unlockPassword by mutableStateOf("")
        private set

    fun isIncludeDevicesSelected(hasExportableDevices: Boolean): Boolean =
        hasExportableDevices && (explicitIncludeDevices ?: true)

    fun updateIncludeDevices(checked: Boolean) {
        if (!scope.isActive) return
        explicitIncludeDevices = checked
        notice = null
    }

    fun updateIncludeSettings(checked: Boolean) {
        if (!scope.isActive) return
        includeSettings = checked
        notice = null
    }

    fun updateEncrypt(enabled: Boolean) {
        if (!scope.isActive) return
        encrypt = enabled
        exportPassword = ""
        exportConfirmation = ""
        notice = null
    }

    fun updateExportPassword(value: String) {
        if (!scope.isActive) return
        exportPassword = value
        notice = null
    }

    fun updateExportConfirmation(value: String) {
        if (!scope.isActive) return
        exportConfirmation = value
        notice = null
    }

    fun updateUnlockPassword(value: String) {
        if (!scope.isActive) return
        unlockPassword = value
    }

    // Reattaching to an open system picker after rotation must not create a second document.
    fun consumeSavePickerLaunch(saveStep: BackupStep.Save): Boolean {
        if (!scope.isActive || !routeForeground || progress != null || step !== saveStep || savePickerLaunchedFor === saveStep) {
            return false
        }
        savePickerLaunchedFor = saveStep
        return true
    }

    val isWorking: Boolean
        get() = progress != null

    val isAwaitingSavePicker: Boolean
        get() = progress == null && step is BackupStep.Save

    private val isBusy: Boolean
        get() = isWorking || step is BackupStep.Save

    // MainAppContent retains this session across covering History/Diagnostics routes even after
    // BackupScreen leaves composition, so route visibility must be synced at the host boundary.
    fun setRouteForeground(foreground: Boolean) {
        if (!scope.isActive || routeForeground == foreground) return
        routeForeground = foreground
        if (!foreground && isAwaitingSavePicker) {
            discardPendingSave(
                pending = step as BackupStep.Save,
                reason = SAVE_CANCEL_REASON_ROUTE_COVERED,
                pickerReturned = false,
            )
        }
    }

    fun cancelSave() {
        if (!scope.isActive || !isAwaitingSavePicker) return
        discardPendingSave(
            pending = step as BackupStep.Save,
            reason = SAVE_CANCEL_REASON_USER,
            pickerReturned = false,
        )
    }

    fun prepare(hasExportableDevices: Boolean) {
        if (!scope.isActive || isBusy) return
        val devices = isIncludeDevicesSelected(hasExportableDevices)
        val settings = includeSettings
        val password = if (encrypt) exportPassword.toCharArray() else null
        val opId = diagnostics.nextOperationId()
        runStep(
            event = "export.prepare",
            opId = opId,
            progressLabel = R.string.backup_preparing,
            workDispatcher = ioDispatcher,
            fields = mapOf("devices" to "$devices", "settings" to "$settings", "encrypted" to "${password != null}"),
            mapError = { failure ->
                when (failure) {
                    is BackupTooLarge -> R.string.backup_export_too_large
                    else -> R.string.backup_prepare_error
                }
            },
        ) {
            try {
                StepTransition(BackupStep.Save(service.prepare(devices, settings, password), opId))
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    fun save(uri: String?) {
        if (!scope.isActive) return
        val pending = step as? BackupStep.Save
        if (pending == null) {
            if (discardedLaunchedSavePickers > 0) {
                discardedLaunchedSavePickers--
                if (uri != null) {
                    record("export.write.late_result_discarded", opId = null)
                    scope.launch(ioDispatcher) { service.deleteDocumentBestEffort(uri) }
                }
                return
            }
            // The OS may have killed the process while CreateDocument was open and returned a
            // fresh empty document URI to a new session. Clean it up and tell the user clearly.
            if (uri != null) {
                val opId = diagnostics.nextOperationId()
                notice = null
                record("export.write.interrupted", opId = opId)
                scope.launch(ioDispatcher) { service.deleteDocumentBestEffort(uri) }
                error = BackupError(R.string.backup_export_interrupted, opId)
            }
            return
        }
        if (progress != null) return
        if (uri == null) {
            // Cancelling the destination picker discards only the prepared buffer, never the form.
            discardPendingSave(
                pending = pending,
                reason = SAVE_CANCEL_REASON_PICKER,
                pickerReturned = true,
            )
            return
        }
        runStep(
            event = "export.write",
            opId = pending.opId,
            progressLabel = R.string.backup_writing,
            workDispatcher = ioDispatcher,
            mapError = { R.string.backup_write_error },
            onFailure = {
                if (step === pending) {
                    pending.bytes.fill(0)
                    savePickerLaunchedFor = null
                    step = BackupStep.Start
                }
            },
        ) {
            try {
                service.write(uri, pending.bytes)
                StepTransition(BackupStep.Start, notice = BackupNotice.Exported)
            } catch (failure: Throwable) {
                service.deleteDocumentBestEffort(uri)
                throw failure
            } finally {
                pending.bytes.fill(0)
            }
        }
    }

    fun open(uri: String?) {
        if (!scope.isActive || uri == null || isBusy) return
        val opId = diagnostics.nextOperationId()
        unlockPassword = ""
        runStep(
            event = "restore.read",
            opId = opId,
            progressLabel = R.string.backup_reading,
            workDispatcher = ioDispatcher,
            mapError = { failure ->
                when (failure) {
                    is UnsupportedBackup -> R.string.backup_version_error
                    is BackupTooLarge -> R.string.backup_too_large
                    is IOException, is SecurityException -> R.string.backup_read_error
                    else -> R.string.backup_invalid
                }
            },
        ) {
            val next = when (val archive = service.read(uri)) {
                is BackupArchive.Locked -> BackupStep.Unlock(archive, opId)
                is BackupArchive.Plain -> BackupStep.Review(archive.contents, encrypted = false, opId)
            }
            StepTransition(next)
        }
    }

    fun unlock() {
        if (!scope.isActive || progress != null) return
        val locked = step as? BackupStep.Unlock ?: return
        val password = unlockPassword.toCharArray()
        runStep(
            event = "restore.unlock",
            opId = locked.opId,
            progressLabel = R.string.backup_reading,
            workDispatcher = cryptoDispatcher,
            mapError = { failure ->
                when (failure) {
                    is UnlockFailed -> R.string.backup_unlock_error
                    is BackupTooLarge -> R.string.backup_too_large
                    else -> R.string.backup_invalid
                }
            },
            onFailure = { failure ->
                // Only UnlockFailed (wrong password or tampered ciphertext) can be retried by
                // editing the password; post-GCM failures (InvalidBackup, BackupTooLarge, etc.)
                // prove the archive itself is unusable, so return to Start and drop the password.
                if (failure !is UnlockFailed && step === locked) {
                    unlockPassword = ""
                    step = BackupStep.Start
                }
            },
        ) {
            try {
                StepTransition(BackupStep.Review(locked.archive.unlock(password), encrypted = true, locked.opId))
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun confirm(plan: RestorePlan) {
        if (!scope.isActive || progress != null) return
        val opId = (step as? BackupStep.Review)?.opId ?: diagnostics.nextOperationId()
        runStep(
            event = "restore.commit",
            opId = opId,
            progressLabel = R.string.backup_restoring,
            workDispatcher = ioDispatcher,
            fields = mapOf(
                "added" to plan.added.toString(),
                "updated" to plan.updated.size.toString(),
                "skipped" to plan.skipped.toString(),
                "settings" to (plan.settings != null).toString(),
            ),
            mapError = { failure ->
                when (failure) {
                    is DevicesChanged -> R.string.backup_changed
                    else -> R.string.backup_restore_error
                }
            },
        ) {
            val restoredNotice = when (val result = service.restore(plan)) {
                RestoreResult.Applied -> BackupNotice.Restored(plan)
                is RestoreResult.RefreshFailed -> {
                    record(
                        "restore.refresh.failed",
                        opId = opId,
                        fields = mapOf("target" to "locale"),
                        failure = result.localeRefreshError,
                    )
                    BackupNotice.Restored(
                        plan = plan,
                        warning = RestoreWarning.LOCALE_REFRESH_FAILED,
                        opId = opId,
                    )
                }

                is RestoreResult.PartialCommit -> {
                    record("restore.partial_commit", opId = opId, failure = result.cause)
                    BackupNotice.Restored(
                        plan = plan,
                        warning = RestoreWarning.PARTIAL_COMMIT,
                        opId = opId,
                    )
                }
            }
            StepTransition(BackupStep.Start, notice = restoredNotice)
        }
    }

    private fun runStep(
        event: String,
        opId: String,
        progressLabel: Int,
        workDispatcher: CoroutineDispatcher,
        fields: Map<String, String> = emptyMap(),
        mapError: (Exception) -> Int,
        onFailure: (Exception) -> Unit = {},
        action: suspend () -> StepTransition,
    ) {
        // Outgoing route animations keep a retired session attached briefly; never mutate
        // state or emit an orphaned *.started diagnostic event onto a cancelled scope.
        if (!scope.isActive || progress != null) return
        progress = progressLabel
        notice = null
        error = null
        record("$event.started", opId = opId, fields = fields)
        scope.launch {
            try {
                val transition = withContext(workDispatcher) { action() }
                val pendingSave = transition.step as? BackupStep.Save
                if (pendingSave != null && !routeForeground) {
                    record("$event.completed", opId = opId)
                    // Another route covered Backup while preparation was running; scrub the buffer
                    // immediately so returning never springs an unexpected system save picker.
                    discardPendingSave(
                        pending = pendingSave,
                        reason = SAVE_CANCEL_REASON_ROUTE_COVERED,
                        pickerReturned = false,
                    )
                    return@launch
                }
                if (step is BackupStep.Save && transition.step !== step) {
                    savePickerLaunchedFor = null
                }
                step = transition.step
                notice = transition.notice
                if (transition.notice == BackupNotice.Exported) {
                    exportPassword = ""
                    exportConfirmation = ""
                } else if (transition.step is BackupStep.Review) {
                    unlockPassword = ""
                }
                record("$event.completed", opId = opId)
            } catch (cancelled: CancellationException) {
                record("$event.cancelled", opId = opId)
                throw cancelled
            } catch (failure: Exception) {
                record("$event.failed", opId = opId, failure = failure)
                onFailure(failure)
                error = BackupError(mapError(failure), opId)
            } finally {
                progress = null
            }
        }
    }

    fun pickerFallback(fallbackAction: String, failure: Throwable?) {
        if (!scope.isActive) return
        diagnostics.record(
            level = DiagnosticLevel.WARN,
            stage = DiagnosticStage.STORAGE,
            event = "backup.picker.fallback",
            opId = (step as? BackupStep.Save)?.opId,
            fields = mapOf(
                "fallbackAction" to fallbackAction,
                "errorType" to (failure?.javaClass?.simpleName ?: "unknown"),
            ),
        )
    }

    fun pickerFailed(failure: Throwable) {
        if (!scope.isActive) return
        val pendingSave = step as? BackupStep.Save
        val opId = pendingSave?.opId ?: diagnostics.nextOperationId()
        record("picker.failed", opId = opId, failure = failure)
        if (pendingSave != null) {
            pendingSave.bytes.fill(0)
            savePickerLaunchedFor = null
            step = BackupStep.Start
        }
        notice = null
        error = BackupError(R.string.backup_picker_error, opId)
    }

    fun dismissError() {
        if (!scope.isActive) return
        error = null
    }

    fun reset() {
        if (!scope.isActive) return
        (step as? BackupStep.Save)?.bytes?.fill(0)
        savePickerLaunchedFor = null
        unlockPassword = ""
        step = BackupStep.Start
        notice = null
        error = null
    }

    fun close() {
        scope.cancel()
        (step as? BackupStep.Save)?.bytes?.fill(0)
        savePickerLaunchedFor = null
        discardedLaunchedSavePickers = 0
        exportPassword = ""
        exportConfirmation = ""
        unlockPassword = ""
        // Drop retained archive data on leave without clearing a non-secret completion banner
        // mid-way through the outgoing route transition.
        if (progress == null && step !is BackupStep.Start) {
            step = BackupStep.Start
            error = null
        }
    }

    private fun discardPendingSave(
        pending: BackupStep.Save,
        reason: String,
        pickerReturned: Boolean,
    ) {
        if (!pickerReturned && savePickerLaunchedFor === pending) {
            discardedLaunchedSavePickers++
        }
        pending.bytes.fill(0)
        savePickerLaunchedFor = null
        step = BackupStep.Start
        record("export.write.cancelled", opId = pending.opId, fields = mapOf("reason" to reason))
    }

    private fun record(
        event: String,
        opId: String?,
        fields: Map<String, String> = emptyMap(),
        failure: Throwable? = null,
    ) {
        // Parser and provider exception messages can contain credentials or private document paths.
        val eventFields = if (failure == null) {
            fields
        } else {
            buildMap {
                putAll(fields)
                put("errorType", failure.javaClass.simpleName)
                if (failure is InvalidBackup) put("reason", failure.reason)
            }
        }
        diagnostics.record(
            level = if (failure == null) DiagnosticLevel.INFO else DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = "backup.$event",
            opId = opId,
            fields = eventFields,
        )
    }

    private companion object {
        const val SAVE_CANCEL_REASON_USER = "user"
        const val SAVE_CANCEL_REASON_PICKER = "picker"
        const val SAVE_CANCEL_REASON_ROUTE_COVERED = "route_covered"
    }
}
