package com.doraemon.windsend.ui.backup

import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.doraemon.windsend.R
import com.doraemon.windsend.backup.BackupArchive
import com.doraemon.windsend.backup.BackupContents
import com.doraemon.windsend.backup.BackupService
import com.doraemon.windsend.backup.BackupTooLarge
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

internal sealed interface BackupStep {
    data object Start : BackupStep
    class Save(val bytes: ByteArray) : BackupStep {
        var launched = false
    }
    class Unlock(val archive: BackupArchive.Locked) : BackupStep
    class Review(val contents: BackupContents, val encrypted: Boolean) : BackupStep {
        var selection by mutableStateOf(RestoreSelection(contents))
    }
    data object Exported : BackupStep
    class Restored(plan: RestorePlan, val refreshFailed: Boolean) : BackupStep {
        val added = plan.added
        val updated = plan.updated.size
        val skipped = plan.skipped
        val settings = plan.settings != null
    }
}

// Retained across Activity recreation, never serialized to the system's saved state bundle.
internal class BackupSession(
    private val service: BackupService,
    private val diagnostics: DiagnosticRecorder,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var operationId: String? = null
    var step by mutableStateOf<BackupStep>(BackupStep.Start)
        private set
    var progress by mutableStateOf<Int?>(null)
        private set
    var error by mutableStateOf<Int?>(null)
        private set

    fun prepare(devices: Boolean, settings: Boolean, password: CharArray?) {
        operationId = diagnostics.nextOperationId()
        runStep(
            "export.prepare", R.string.backup_preparing, R.string.backup_prepare_error,
            mapOf("devices" to "$devices", "settings" to "$settings", "encrypted" to "${password != null}"),
        ) {
            try {
                BackupStep.Save(service.prepare(devices, settings, password))
            } finally {
                password?.fill('\u0000')
            }
        }
    }

    fun save(uri: Uri?) {
        val pending = step as? BackupStep.Save ?: return
        if (uri == null) return reset()
        runStep("export.write", R.string.backup_writing, R.string.backup_write_error) {
            try {
                service.write(uri, pending.bytes)
                BackupStep.Exported
            } finally {
                pending.bytes.fill(0)
            }
        }
    }

    fun open(uri: Uri?) {
        if (uri == null) return
        operationId = diagnostics.nextOperationId()
        runStep("restore.read", R.string.backup_reading, R.string.backup_invalid, ioError = R.string.backup_read_error) {
            when (val archive = service.read(uri)) {
                is BackupArchive.Locked -> BackupStep.Unlock(archive)
                is BackupArchive.Plain -> BackupStep.Review(archive.contents, encrypted = false)
            }
        }
    }

    fun unlock(password: CharArray) {
        val locked = step as? BackupStep.Unlock ?: return
        runStep("restore.unlock", R.string.backup_reading, R.string.backup_invalid) {
            try {
                BackupStep.Review(locked.archive.unlock(password), encrypted = true)
            } finally {
                password.fill('\u0000')
            }
        }
    }

    fun confirm(plan: RestorePlan) {
        runStep(
            "restore.commit", R.string.backup_restoring, R.string.backup_restore_error,
            mapOf(
                "added" to plan.added.toString(), "updated" to plan.updated.size.toString(),
                "skipped" to plan.skipped.toString(), "settings" to (plan.settings != null).toString(),
            ),
        ) {
            val result = service.restore(plan)
            if (result is RestoreResult.RefreshFailed) record("restore.refresh.failed", failure = result.cause)
            BackupStep.Restored(plan, refreshFailed = result is RestoreResult.RefreshFailed)
        }
    }

    private fun runStep(
        event: String,
        progressLabel: Int,
        fallback: Int,
        fields: Map<String, String> = emptyMap(),
        ioError: Int = fallback,
        action: suspend () -> BackupStep,
    ) {
        if (progress != null) return
        progress = progressLabel
        error = null
        record("$event.started", fields)
        scope.launch {
            try {
                step = withContext(Dispatchers.IO) { action() }
                record("$event.completed")
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                record("$event.failed", failure = failure)
                if (step is BackupStep.Save) step = BackupStep.Start
                error = when (failure) {
                    is UnlockFailed -> R.string.backup_unlock_error
                    is UnsupportedBackup -> R.string.backup_version_error
                    is BackupTooLarge -> R.string.backup_too_large
                    is DevicesChanged -> R.string.backup_changed
                    is IOException, is SecurityException -> ioError
                    else -> fallback
                }
            } finally {
                progress = null
            }
        }
    }

    fun pickerFailed(failure: Exception) {
        record("picker.failed", failure = failure)
        reset()
        error = R.string.backup_picker_error
    }

    fun dismissError() {
        error = null
    }

    fun reset() {
        (step as? BackupStep.Save)?.bytes?.fill(0)
        step = BackupStep.Start
        error = null
        operationId = null
    }

    fun close() {
        scope.cancel()
        if (progress == null) reset()
    }

    private fun record(event: String, fields: Map<String, String> = emptyMap(), failure: Exception? = null) {
        // Parser and provider exception messages can contain credentials or private document paths.
        diagnostics.record(
            level = if (failure == null) DiagnosticLevel.INFO else DiagnosticLevel.ERROR,
            stage = DiagnosticStage.STORAGE,
            event = "backup.$event",
            opId = operationId,
            fields = if (failure == null) fields else mapOf("errorType" to failure.javaClass.simpleName),
        )
    }
}
